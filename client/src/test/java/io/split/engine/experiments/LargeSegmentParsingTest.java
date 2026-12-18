package io.split.engine.experiments;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import io.split.client.dtos.Condition;
import io.split.client.dtos.Matcher;
import io.split.client.dtos.MatcherType;
import io.split.client.dtos.Partition;
import io.split.client.dtos.RuleBasedSegment;
import io.split.client.dtos.Split;
import io.split.client.dtos.Status;
import io.split.client.dtos.UserDefinedLargeSegmentMatcherData;
import io.split.engine.ConditionsTestUtil;
import io.split.engine.evaluator.Labels;
import io.split.engine.matchers.AttributeMatcher;
import io.split.engine.matchers.LargeSegmentMatcher;
import io.split.engine.matchers.LargeSegmentNotReadyException;
import io.split.grammar.Treatments;
import io.split.storages.RuleBasedSegmentCacheConsumer;
import io.split.storages.SplitCacheCommons;
import io.split.storages.memory.InMemoryCacheImp;
import io.split.storages.memory.RuleBasedSegmentCacheInMemoryImp;
import io.split.client.interceptors.FlagSetsFilterImpl;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

public class LargeSegmentParsingTest {

    private static Matcher largeSegmentMatcher(String name, boolean negate) {
        Matcher matcher = new Matcher();
        matcher.matcherType = MatcherType.IN_LARGE_SEGMENT;
        matcher.negate = negate;
        matcher.userDefinedLargeSegmentMatcherData = new UserDefinedLargeSegmentMatcherData();
        matcher.userDefinedLargeSegmentMatcherData.largeSegmentName = name;
        return matcher;
    }

    private static Condition condition(Matcher... matchers) {
        List<Partition> partitions = Lists.newArrayList(ConditionsTestUtil.partition("on", 100));
        return matchers.length == 1 ? ConditionsTestUtil.and(matchers[0], partitions)
                : ConditionsTestUtil.and(matchers[0], matchers[1], partitions);
    }

    private static Split split(String name, Condition... conditions) {
        Split split = new Split();
        split.name = name;
        split.seed = 1;
        split.trafficAllocation = 100;
        split.trafficAllocationSeed = 1;
        split.status = Status.ACTIVE;
        split.conditions = Lists.newArrayList(conditions);
        split.defaultTreatment = Treatments.OFF;
        split.trafficTypeName = "user";
        split.changeNumber = 1;
        split.algo = 1;
        split.prerequisites = new ArrayList<>();
        return split;
    }

    private static RuleBasedSegment ruleBasedSegment(String name, Condition... conditions) {
        RuleBasedSegment rbs = new RuleBasedSegment();
        rbs.name = name;
        rbs.status = Status.ACTIVE;
        rbs.trafficTypeName = "user";
        rbs.changeNumber = 1;
        rbs.conditions = Lists.newArrayList(conditions);
        rbs.excluded = new io.split.client.dtos.Excluded();
        rbs.excluded.keys = new ArrayList<>();
        rbs.excluded.segments = new ArrayList<>();
        return rbs;
    }

    // PARSE-001: a flag with IN_LARGE_SEGMENT parses into the large segment matcher, not the unsupported template.
    @Test
    public void flagWithLargeSegmentParses() {
        ParsedSplit parsed = new SplitParser().parse(split("flag", condition(largeSegmentMatcher("vip", false))));

        Assert.assertNotNull(parsed);
        ParsedCondition parsedCondition = parsed.parsedConditions().get(0);
        Assert.assertNotEquals(Labels.UNSUPPORTED_MATCHER, parsedCondition.label());
        AttributeMatcher attributeMatcher = parsedCondition.matcher().attributeMatchers().get(0);
        Assert.assertFalse(attributeMatcher.toString().isEmpty());
        Assert.assertEquals(Sets.newHashSet("vip"), parsed.getLargeSegmentsNames());
        Assert.assertTrue(parsed.getSegmentsNames().isEmpty());
    }

    // PARSE-002: missing matcher data is a parse failure, never the unsupported template or a silent false.
    @Test
    public void missingLargeSegmentDataIsNotParsed() {
        Matcher matcher = largeSegmentMatcher("vip", false);
        matcher.userDefinedLargeSegmentMatcherData = null;

        Assert.assertNull(new SplitParser().parse(split("flag", condition(matcher))));
    }

    @Test
    public void missingLargeSegmentNameIsNotParsed() {
        Assert.assertNull(new SplitParser().parse(split("flag", condition(largeSegmentMatcher(null, false)))));
    }

    // PARSE-003: an unknown matcher still gets the unsupported template.
    @Test
    public void unknownMatcherStillUsesUnsupportedTemplate() {
        Matcher unknown = largeSegmentMatcher("vip", false);
        unknown.matcherType = null;

        ParsedSplit parsed = new SplitParser().parse(split("flag", condition(unknown)));

        Assert.assertEquals(Labels.UNSUPPORTED_MATCHER, parsed.parsedConditions().get(0).label());
    }

    // PARSE-004 / REF: rule-based segment conditions, negated or combined with a standard segment.
    @Test
    public void ruleBasedSegmentWithLargeSegmentParses() {
        ParsedRuleBasedSegment parsed = new RuleBasedSegmentParser().parse(ruleBasedSegment("rbs",
                condition(largeSegmentMatcher("vip", true), ConditionsTestUtil.userDefinedSegmentMatcher("employees", false))));

        Assert.assertNotNull(parsed);
        Assert.assertEquals(Sets.newHashSet("vip"), parsed.getLargeSegmentsNames());
        Assert.assertEquals(Sets.newHashSet("employees"), parsed.getSegmentsNames());
    }

    // REF-001: duplicated and negated references are returned once.
    @Test
    public void splitReturnsDeduplicatedLargeSegmentNames() {
        ParsedSplit parsed = new SplitParser().parse(split("flag",
                condition(largeSegmentMatcher("a", false)),
                condition(largeSegmentMatcher("a", true), largeSegmentMatcher("b", false))));

        Assert.assertEquals(Sets.newHashSet("a", "b"), parsed.getLargeSegmentsNames());
    }

    @Test
    public void splitCacheReturnsLargeSegmentsAndRecomputesOnRemoval() {
        InMemoryCacheImp cache = new InMemoryCacheImp(new FlagSetsFilterImpl(new java.util.HashSet<>()));
        SplitParser parser = new SplitParser();
        Assert.assertTrue(cache.getLargeSegments().isEmpty());

        cache.putMany(Lists.newArrayList(
                parser.parse(split("f1", condition(largeSegmentMatcher("a", false)))),
                parser.parse(split("f2", condition(largeSegmentMatcher("a", false)))),
                parser.parse(split("f3", condition(largeSegmentMatcher("b", false)))),
                parser.parse(split("f4", condition(ConditionsTestUtil.userDefinedSegmentMatcher("employees", false))))));

        Assert.assertEquals(Sets.newHashSet("a", "b"), cache.getLargeSegments());
        Assert.assertEquals(Sets.newHashSet("employees"), cache.getSegments());

        cache.remove("f3");
        Assert.assertEquals(Sets.newHashSet("a"), cache.getLargeSegments());
    }

    @Test
    public void ruleBasedSegmentCacheReturnsLargeSegmentsAndRecomputesOnRemoval() {
        RuleBasedSegmentCacheInMemoryImp cache = new RuleBasedSegmentCacheInMemoryImp();
        RuleBasedSegmentParser parser = new RuleBasedSegmentParser();
        Assert.assertTrue(cache.getLargeSegments().isEmpty());

        cache.update(Lists.newArrayList(
                parser.parse(ruleBasedSegment("r1", condition(largeSegmentMatcher("a", false)))),
                parser.parse(ruleBasedSegment("r2", condition(largeSegmentMatcher("b", false))))), null, 1);
        Assert.assertEquals(Sets.newHashSet("a", "b"), cache.getLargeSegments());

        cache.update(null, Lists.newArrayList("r2"), 2);
        Assert.assertEquals(Sets.newHashSet("a"), cache.getLargeSegments());
    }

    // CACHE-001 / COMPAT-001: implementations written before this change keep compiling and return empty.
    @Test
    public void defaultAccessorsReturnEmptySets() {
        SplitCacheCommons splitCache = new SplitCacheCommons() {
            @Override
            public long getChangeNumber() {
                return 0;
            }

            @Override
            public Set<String> getSegments() {
                return Collections.singleton("s");
            }
        };
        RuleBasedSegmentCacheConsumer rbsCache = anOldStyleConsumer();

        Assert.assertNotNull(splitCache.getLargeSegments());
        Assert.assertTrue(splitCache.getLargeSegments().isEmpty());
        Assert.assertNotNull(rbsCache.getLargeSegments());
        Assert.assertTrue(rbsCache.getLargeSegments().isEmpty());
    }

    private static RuleBasedSegmentCacheConsumer anOldStyleConsumer() {
        return new RuleBasedSegmentCacheConsumer() {
            @Override
            public ParsedRuleBasedSegment get(String name) {
                return null;
            }

            @Override
            public java.util.Collection<ParsedRuleBasedSegment> getAll() {
                return Collections.emptyList();
            }

            @Override
            public List<String> ruleBasedSegmentNames() {
                return Collections.emptyList();
            }

            @Override
            public boolean contains(Set<String> ruleBasedSegmentNames) {
                return false;
            }

            @Override
            public long getChangeNumber() {
                return 0;
            }

            @Override
            public Set<String> getSegments() {
                return Collections.emptySet();
            }
        };
    }

    @Test
    public void matcherNeverAnswersFalseWithoutStorage() {
        LargeSegmentMatcher matcher = new LargeSegmentMatcher("vip");

        for (int i = 0; i < 2; i++) {
            try {
                matcher.match("key", null, null, null);
                Assert.fail("expected LargeSegmentNotReadyException");
            } catch (LargeSegmentNotReadyException expected) {
                Assert.assertEquals("vip", expected.getLargeSegmentName());
                Assert.assertEquals(io.split.engine.evaluator.Labels.LS_ENGINE_MISSING, expected.getLabel());
                // expected and repeatable: it must not carry a stack trace
                Assert.assertEquals(0, expected.getStackTrace().length);
            }
        }
    }
}
