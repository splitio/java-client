package io.split.storages.memory;

import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

public class InMemoryLargeSegmentStorage implements LargeSegmentConsumerStorage, LargeSegmentProducerStorage {
    private static final Logger _log = LoggerFactory.getLogger(InMemoryLargeSegmentStorage.class);
    private static final int MAX_KEY_BYTES = 250;
    private static final int INITIAL_OFFSET_CAPACITY = 16;
    private static final byte[] NO_KEYS = new byte[0];
    private static final int[] NO_OFFSETS = new int[0];

    private final ConcurrentHashMap<String, AtomicReference<Generation>> _segments = new ConcurrentHashMap<>();
    private final Object _writerLock = new Object();
    private final long _maxKeys;
    private volatile long _totalKeys;
    static final int CAPACITY_LOG_CACHE_SIZE = 1000;
    final ConcurrentHashMap<String, String> _capacityLogDiagnostics;

    public InMemoryLargeSegmentStorage(long maxKeys) {
        this(maxKeys, new ConcurrentHashMap<>());
    }

    InMemoryLargeSegmentStorage(long maxKeys, ConcurrentHashMap<String, String> capacityLogDiagnostics) {
        if (maxKeys < 0) {
            throw new IllegalArgumentException("maxKeys must be non-negative");
        }
        _maxKeys = maxKeys;
        _capacityLogDiagnostics = capacityLogDiagnostics;
    }

    @Override
    public LookupResult contains(String name, String key) {
        AtomicReference<Generation> slot = _segments.get(name);
        Generation generation = slot == null ? null : slot.get();
        if (generation == null) {
            return new LookupResult(State.NOT_READY, -1, false);
        }
        if (generation._state != State.VALID) {
            return new LookupResult(generation._state, generation._cn, false);
        }

        byte[] encoded = encode(key);
        if (encoded == null || encoded.length == 0 || encoded.length > MAX_KEY_BYTES) {
            return new LookupResult(State.VALID, generation._cn, false);
        }
        return new LookupResult(State.VALID, generation._cn, contains(generation, encoded));
    }

    @Override
    public Set<String> segmentNames() {
        Set<String> names = new HashSet<>();
        for (Map.Entry<String, AtomicReference<Generation>> entry : _segments.entrySet()) {
            if (entry.getValue().get() != null) {
                names.add(entry.getKey());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** Returns the number of valid large segments currently stored. */
    @Override
    public long getSegmentCount() {
        long count = 0;
        for (AtomicReference<Generation> slot : _segments.values()) {
            Generation generation = slot.get();
            if (generation != null && (generation._state == State.VALID || generation._state == State.EMPTY)) {
                count++;
            }
        }
        return count;
    }

    /** Returns the aggregate number of keys in valid large segments. */
    @Override
    public long getKeyCount() {
        return _totalKeys;
    }

    @Override
    public List<Integer> acceptedFormats() {
        return Collections.singletonList(1);
    }

    @Override
    public boolean canAdmit(String name, long k) {
        return canAdmit(commitToken(name), name, k);
    }

    @Override
    public CommitToken commitToken(String name) {
        return name == null ? null : start(name);
    }

    @Override
    public boolean canAdmit(CommitToken token, String name, long k) {
        if (k < 0) {
            return false;
        }
        BuildStart start = commitStart(token);
        if (start == null || name == null) {
            return false;
        }
        synchronized (_writerLock) {
            if (_segments.get(name) != start._slot || start._slot.get() != start._generation) {
                return false;
            }
            Generation current = start._generation;
            if (!wouldExceed(k, keyCount(current))) {
                return true;
            }
            start._slot.set(new Generation(State.CAPACITY_EXCEEDED, diagnosticCn(current), NO_KEYS, NO_OFFSETS));
            _totalKeys -= keyCount(current);
            logCapacityExceeded(name, k);
            return false;
        }
    }

    @Override
    public ApplyResult applySnapshot(String name, long expectedStartCn, long targetCn, long k, InputStream decompressingStream) {
        return applySnapshot(commitToken(name), name, expectedStartCn, targetCn, k, decompressingStream);
    }

    @Override
    public ApplyResult applySnapshot(CommitToken token, String name, long expectedStartCn, long targetCn, long k,
                                     InputStream decompressingStream) {
        BuildStart start = commitStart(token);
        if (start == null || name == null) {
            closeInvalidSnapshot(name, decompressingStream);
            return new StaleCommit();
        }
        KeyData candidate;
        try {
            candidate = parseSnapshot(decompressingStream);
        } catch (InvalidContentException e) {
            return new Invalid(SNAPSHOT_INVALID);
        } catch (IOException e) {
            return new Error(STREAM_ERROR, e);
        }
        if (k < 0 || k != candidate.keyCount()) {
            return new Invalid(SNAPSHOT_INVALID);
        }

        synchronized (_writerLock) {
            if (!canCommit(name, start, expectedStartCn)) {
                return new StaleCommit();
            }
            int previousCount = keyCount(start._generation);
            if (wouldExceed(candidate.keyCount(), previousCount)) {
                start._slot.set(new Generation(State.CAPACITY_EXCEEDED, diagnosticCn(start._generation), NO_KEYS, NO_OFFSETS));
                _totalKeys -= previousCount;
                logCapacityExceeded(name, k);
                return new CapacityExceeded();
            }
            Generation generation = new Generation(State.VALID, targetCn, candidate._keys, candidate._offsets);
            start._slot.set(generation);
            _totalKeys += candidate.keyCount() - previousCount;
            _capacityLogDiagnostics.remove(name);
            return new Committed(targetCn, candidate.keyCount());
        }
    }

    @Override
    public ApplyResult applyDeltaChain(String name, long expectedStartCn, long targetCn, List<DeltaHop> orderedHops) {
        return applyDeltaChain(commitToken(name), name, expectedStartCn, targetCn, orderedHops);
    }

    @Override
    public ApplyResult applyDeltaChain(CommitToken token, String name, long expectedStartCn, long targetCn,
                                       List<DeltaHop> orderedHops) {
        try {
            return applyDeltaChainInternal(name, commitStart(token), expectedStartCn, targetCn, orderedHops);
        } finally {
            closeDeltaStreams(name, orderedHops);
        }
    }

    private ApplyResult applyDeltaChainInternal(String name, BuildStart start, long expectedStartCn, long targetCn,
                                                List<DeltaHop> orderedHops) {
        if (start == null || name == null) {
            return new StaleCommit();
        }
        Generation base = start._generation;
        if (base == null || (base._state != State.VALID && base._state != State.EMPTY)) {
            return new Invalid(DELTA_INVALID);
        }

        Generation candidate = base._state == State.EMPTY
                ? new Generation(State.VALID, base._cn, new byte[0], new int[] {0})
                : base;
        for (DeltaHop hop : orderedHops) {
            DeltaData delta;
            try {
                delta = parseDelta(hop.stream());
            } catch (InvalidContentException e) {
                return new Invalid(DELTA_INVALID);
            } catch (IOException e) {
                return new Error(STREAM_ERROR, e);
            }
            candidate = merge(candidate, delta, hop.tc());
        }

        synchronized (_writerLock) {
            if (!canCommit(name, start, expectedStartCn)) {
                return new StaleCommit();
            }
            int previousCount = keyCount(start._generation);
            if (wouldExceed(candidate.keyCount(), previousCount)) {
                logCapacityExceeded(name, candidate.keyCount());
                return new CapacityExceeded();
            }
            Generation generation = new Generation(State.VALID, targetCn, candidate._keys, candidate._offsets);
            start._slot.set(generation);
            _totalKeys += candidate.keyCount() - previousCount;
            _capacityLogDiagnostics.remove(name);
            return new Committed(targetCn, candidate.keyCount());
        }
    }

    @Override
    public ApplyResult setEmpty(String name, long expectedStartCn, long cn) {
        return setEmpty(commitToken(name), name, expectedStartCn, cn);
    }

    @Override
    public ApplyResult setEmpty(CommitToken token, String name, long expectedStartCn, long cn) {
        BuildStart start = commitStart(token);
        if (start == null || name == null) {
            return new StaleCommit();
        }
        synchronized (_writerLock) {
            if (!canCommit(name, start, expectedStartCn)) {
                return new StaleCommit();
            }
            int previousCount = keyCount(start._generation);
            start._slot.set(new Generation(State.EMPTY, cn, NO_KEYS, NO_OFFSETS));
            _totalKeys -= previousCount;
            _capacityLogDiagnostics.remove(name);
            return new Committed(cn, 0);
        }
    }

    @Override
    public long changeNumber(String name) {
        AtomicReference<Generation> slot = _segments.get(name);
        Generation generation = slot == null ? null : slot.get();
        return syncableCn(generation);
    }

    @Override
    public void remove(String name) {
        synchronized (_writerLock) {
            _capacityLogDiagnostics.remove(name);
            AtomicReference<Generation> removed = _segments.remove(name);
            if (removed != null) {
                _totalKeys -= keyCount(removed.get());
            }
        }
    }

    @Override
    public void markCorrupt(String name) {
        AtomicReference<Generation> slot = slot(name);
        synchronized (_writerLock) {
            if (_segments.get(name) != slot) {
                return;
            }
            Generation current = slot.get();
            slot.set(new Generation(State.CORRUPT, diagnosticCn(current), NO_KEYS, NO_OFFSETS));
            _totalKeys -= keyCount(current);
        }
    }

    private AtomicReference<Generation> slot(String name) {
        AtomicReference<Generation> slot = _segments.get(name);
        if (slot != null) {
            return slot;
        }
        AtomicReference<Generation> newSlot = new AtomicReference<>();
        AtomicReference<Generation> existing = _segments.putIfAbsent(name, newSlot);
        return existing == null ? newSlot : existing;
    }

    private static BuildStart commitStart(CommitToken token) {
        return token instanceof BuildStart ? (BuildStart) token : null;
    }

    private BuildStart start(String name) {
        AtomicReference<Generation> slot = slot(name);
        return new BuildStart(slot, slot.get());
    }

    private boolean canCommit(String name, BuildStart start, long expectedStartCn) {
        return _segments.get(name) == start._slot
                && start._slot.get() == start._generation
                && syncableCn(start._generation) == expectedStartCn;
    }

    private boolean wouldExceed(long candidateCount, int previousCount) {
        long otherSegmentsCount = _totalKeys - previousCount;
        return candidateCount > _maxKeys - otherSegmentsCount;
    }

    private void logCapacityExceeded(String name, long requestedKeys) {
        String diagnostic = requestedKeys + "|" + _maxKeys;
        if (!_capacityLogDiagnostics.containsKey(name) && _capacityLogDiagnostics.size() >= CAPACITY_LOG_CACHE_SIZE) {
            // Best-effort deduplication: arbitrary eviction can permit a repeated log after enough churn.
            _capacityLogDiagnostics.remove(_capacityLogDiagnostics.keys().nextElement());
        }
        if (!diagnostic.equals(_capacityLogDiagnostics.put(name, diagnostic))) {
            _log.error("Large segment {} requires {} keys, exceeding memory cap {}", name, requestedKeys, _maxKeys);
        }
    }

    private static void closeInvalidSnapshot(String name, InputStream stream) {
        try (InputStream input = stream) {
            // Invalid commits still own and must close their downloaded stream.
        } catch (IOException e) {
            _log.warn("Error closing invalid large segment {} snapshot stream", name, e);
        }
    }

    private static void closeDeltaStreams(String name, List<DeltaHop> orderedHops) {
        for (DeltaHop hop : orderedHops) {
            try {
                hop.stream().close();
            } catch (IOException e) {
                _log.warn("Error closing large segment delta stream for segment {} (sc={}, tc={})",
                        name, hop.sc(), hop.tc(), e);
            }
        }
    }

    private static KeyData parseSnapshot(InputStream stream) throws IOException, InvalidContentException {
        try (InputStream input = stream) {
            ByteLineReader reader = new ByteLineReader(input, MAX_KEY_BYTES);
            KeyBuffer buffer = new KeyBuffer();
            byte[] line;
            while ((line = reader.readLine()) != null) {
                validateKey(line);
                buffer.append(line);
            }
            return buffer.build();
        }
    }

    private static DeltaData parseDelta(InputStream stream) throws IOException, InvalidContentException {
        ByteLineReader reader = new ByteLineReader(stream, MAX_KEY_BYTES + 1);
        KeyBuffer keys = new KeyBuffer();
        ByteArrayOutputStream operations = new ByteArrayOutputStream();
        byte[] line;
        while ((line = reader.readLine()) != null) {
            if (line.length < 2 || (line[0] != '+' && line[0] != '-')) {
                throw new InvalidContentException();
            }
            byte[] key = Arrays.copyOfRange(line, 1, line.length);
            validateKey(key);
            keys.append(key);
            operations.write(line[0]);
        }
        return new DeltaData(keys.build(), operations.toByteArray());
    }

    private static void validateKey(byte[] key) throws InvalidContentException {
        if (key.length < 1 || key.length > MAX_KEY_BYTES) {
            throw new InvalidContentException();
        }
        for (byte value : key) {
            if (value == '\r') {
                throw new InvalidContentException();
            }
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(key));
        } catch (CharacterCodingException e) {
            throw new InvalidContentException();
        }
    }

    private static Generation merge(Generation base, DeltaData delta, long cn) {
        KeyBuffer merged = new KeyBuffer();
        int baseIndex = 0;
        int deltaIndex = 0;
        int baseCount = base.keyCount();
        int deltaCount = delta._keys.keyCount();
        while (baseIndex < baseCount && deltaIndex < deltaCount) {
            int comparison = compare(base._keys, base._offsets[baseIndex], base._offsets[baseIndex + 1],
                    delta._keys._keys, delta._keys._offsets[deltaIndex], delta._keys._offsets[deltaIndex + 1]);
            if (comparison < 0) {
                merged.append(base._keys, base._offsets[baseIndex], base._offsets[baseIndex + 1]);
                baseIndex++;
            } else if (comparison > 0) {
                if (delta._operations[deltaIndex] == '+') {
                    merged.append(delta._keys._keys, delta._keys._offsets[deltaIndex], delta._keys._offsets[deltaIndex + 1]);
                }
                deltaIndex++;
            } else {
                if (delta._operations[deltaIndex] == '+') {
                    merged.append(base._keys, base._offsets[baseIndex], base._offsets[baseIndex + 1]);
                }
                baseIndex++;
                deltaIndex++;
            }
        }
        while (baseIndex < baseCount) {
            merged.append(base._keys, base._offsets[baseIndex], base._offsets[baseIndex + 1]);
            baseIndex++;
        }
        while (deltaIndex < deltaCount) {
            if (delta._operations[deltaIndex] == '+') {
                merged.append(delta._keys._keys, delta._keys._offsets[deltaIndex], delta._keys._offsets[deltaIndex + 1]);
            }
            deltaIndex++;
        }
        KeyData keys = merged.build();
        return new Generation(State.VALID, cn, keys._keys, keys._offsets);
    }

    private static byte[] encode(String key) {
        if (key == null) {
            return null;
        }
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(key));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static boolean contains(Generation generation, byte[] key) {
        int low = 0;
        int high = generation.keyCount() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            int comparison = compare(key, 0, key.length,
                    generation._keys, generation._offsets[middle], generation._offsets[middle + 1]);
            if (comparison == 0) {
                return true;
            }
            if (comparison < 0) {
                high = middle - 1;
            } else {
                low = middle + 1;
            }
        }
        return false;
    }

    private static int compare(byte[] left, int leftStart, int leftEnd, byte[] right, int rightStart, int rightEnd) {
        int leftLength = leftEnd - leftStart;
        int rightLength = rightEnd - rightStart;
        int commonLength = Math.min(leftLength, rightLength);
        for (int index = 0; index < commonLength; index++) {
            int leftByte = left[leftStart + index] & 0xff;
            int rightByte = right[rightStart + index] & 0xff;
            if (leftByte != rightByte) {
                return leftByte < rightByte ? -1 : 1;
            }
        }
        return Integer.compare(leftLength, rightLength);
    }

    private static long diagnosticCn(Generation generation) {
        return generation == null ? -1 : generation._cn;
    }

    private static long syncableCn(Generation generation) {
        if (generation == null || (generation._state != State.VALID && generation._state != State.EMPTY)) {
            return -1;
        }
        return generation._cn;
    }

    private static int keyCount(Generation generation) {
        return generation == null || generation._state != State.VALID ? 0 : generation.keyCount();
    }

    private static final class BuildStart implements CommitToken {
        private final AtomicReference<Generation> _slot;
        private final Generation _generation;

        private BuildStart(AtomicReference<Generation> slot, Generation generation) {
            _slot = slot;
            _generation = generation;
        }
    }

    private static final class Generation {
        private final State _state;
        private final long _cn;
        private final byte[] _keys;
        private final int[] _offsets;

        private Generation(State state, long cn, byte[] keys, int[] offsets) {
            _state = state;
            _cn = cn;
            _keys = keys;
            _offsets = offsets;
        }

        private int keyCount() {
            return _offsets.length - 1;
        }
    }

    private static final class KeyData {
        private final byte[] _keys;
        private final int[] _offsets;

        private KeyData(byte[] keys, int[] offsets) {
            _keys = keys;
            _offsets = offsets;
        }

        private int keyCount() {
            return _offsets.length - 1;
        }
    }

    private static final class DeltaData {
        private final KeyData _keys;
        private final byte[] _operations;

        private DeltaData(KeyData keys, byte[] operations) {
            _keys = keys;
            _operations = operations;
        }
    }

    private static final class KeyBuffer {
        private byte[] _keys = new byte[256];
        private int[] _offsets = new int[INITIAL_OFFSET_CAPACITY];
        private int _size;
        private int _keyCount;

        private KeyBuffer() {
            _offsets[0] = 0;
        }

        private void append(byte[] key) throws InvalidContentException {
            if (_keyCount > 0) {
                int previousStart = _offsets[_keyCount - 1];
                int previousEnd = _offsets[_keyCount];
                if (compare(_keys, previousStart, previousEnd, key, 0, key.length) >= 0) {
                    throw new InvalidContentException();
                }
            }
            appendUnchecked(key, 0, key.length);
        }

        private void append(byte[] key, int start, int end) {
            appendUnchecked(key, start, end);
        }

        private void appendUnchecked(byte[] key, int start, int end) {
            int length = end - start;
            ensureKeyCapacity(_size + length);
            System.arraycopy(key, start, _keys, _size, length);
            _size += length;
            if (_keyCount + 1 == _offsets.length) {
                _offsets = Arrays.copyOf(_offsets, _offsets.length * 2);
            }
            _offsets[++_keyCount] = _size;
        }

        private void ensureKeyCapacity(int requiredCapacity) {
            if (requiredCapacity <= _keys.length) {
                return;
            }
            int newCapacity = _keys.length;
            while (newCapacity < requiredCapacity) {
                newCapacity = Math.max(newCapacity * 2, requiredCapacity);
            }
            _keys = Arrays.copyOf(_keys, newCapacity);
        }

        private KeyData build() {
            return new KeyData(Arrays.copyOf(_keys, _size), Arrays.copyOf(_offsets, _keyCount + 1));
        }
    }

    private static final class ByteLineReader {
        private static final int BUFFER_SIZE = 8192;
        private final InputStream _input;
        private final int _maxLineBytes;
        private final byte[] _buffer = new byte[BUFFER_SIZE];
        private int _position;
        private int _limit;

        private ByteLineReader(InputStream input, int maxLineBytes) {
            _input = input;
            _maxLineBytes = maxLineBytes;
        }

        private byte[] readLine() throws IOException, InvalidContentException {
            if (_limit == -1) {
                return null;
            }
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            while (true) {
                if (_position == _limit) {
                    _limit = _input.read(_buffer);
                    _position = 0;
                    if (_limit == 0) {
                        int value = _input.read();
                        if (value == -1) {
                            _limit = -1;
                        } else {
                            _buffer[0] = (byte) value;
                            _limit = 1;
                        }
                    }
                    if (_limit == -1) {
                        return line.size() == 0 ? null : line.toByteArray();
                    }
                }
                while (_position < _limit) {
                    byte value = _buffer[_position++];
                    if (value == '\n') {
                        return line.toByteArray();
                    }
                    if (line.size() == _maxLineBytes) {
                        throw new InvalidContentException();
                    }
                    line.write(value);
                }
            }
        }
    }

    private static final class InvalidContentException extends Exception {
        private static final long serialVersionUID = 1L;
    }
}
