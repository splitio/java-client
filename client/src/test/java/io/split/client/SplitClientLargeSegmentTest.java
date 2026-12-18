package io.split.client;

import io.split.client.dtos.DecoratedImpression;
import io.split.client.dtos.FallbackTreatmentCalculatorImp;
import io.split.client.events.NoopEventsStorageImp;
import io.split.client.impressions.ImpressionsManager;
import io.split.client.interceptors.FlagSetsFilterImpl;
import io.split.engine.SDKReadinessGates;
import io.split.engine.evaluator.Evaluator;
import io.split.engine.evaluator.EvaluatorImp;
import io.split.engine.evaluator.Labels;
import io.split.grammar.Treatments;
import io.split.storages.SplitCacheConsumer;
import io.split.telemetry.domain.enums.MethodEnum;
import io.split.telemetry.storage.TelemetryStorage;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

public class SplitClientLargeSegmentTest {
    private static final String KEY = "key";
    private static final String FLAG = "flag";

    @Test
    public void largeSegmentLabelsRespectConfigurationAndDoNotCountExceptions() {
        assertLabelsAndTelemetry(true);
        assertLabelsAndTelemetry(false);
    }

    private static void assertLabelsAndTelemetry(boolean labelsEnabled) {
        Evaluator evaluator = Mockito.mock(Evaluator.class);
        ImpressionsManager impressionsManager = Mockito.mock(ImpressionsManager.class);
        TelemetryStorage telemetry = Mockito.mock(TelemetryStorage.class);
        SplitClientConfig.Builder configBuilder = SplitClientConfig.builder().setBlockUntilReadyTimeout(100);
        if (!labelsEnabled) {
            configBuilder.disableLabels();
        }

        Mockito.when(evaluator.evaluateFeature(KEY, null, FLAG, Collections.emptyMap())).thenReturn(result(Labels.LS_NOT_READY));
        Map<String, EvaluatorImp.TreatmentLabelAndChangeNumber> bulk = new HashMap<>();
        bulk.put(FLAG, result(Labels.LS_CAPACITY_EXCEEDED));
        Mockito.when(evaluator.evaluateFeatures(KEY, null, Collections.singletonList(FLAG), Collections.emptyMap()))
                .thenReturn(bulk);
        Map<String, EvaluatorImp.TreatmentLabelAndChangeNumber> bySet = new HashMap<>();
        bySet.put(FLAG, result(Labels.LS_ENGINE_MISSING));
        Mockito.when(evaluator.evaluateFeaturesByFlagSets(KEY, null, Collections.singletonList("set"), null)).thenReturn(bySet);

        SplitClientImpl client = new SplitClientImpl(Mockito.mock(SplitFactory.class), Mockito.mock(SplitCacheConsumer.class),
                impressionsManager, NoopEventsStorageImp.create(), configBuilder.build(), Mockito.mock(SDKReadinessGates.class),
                evaluator, telemetry, telemetry, new FlagSetsFilterImpl(new HashSet<>()),
                new FallbackTreatmentCalculatorImp(null));

        Assert.assertEquals(Treatments.CONTROL, client.getTreatment(KEY, FLAG));
        Assert.assertEquals(Treatments.CONTROL, client.getTreatments(KEY, Collections.singletonList(FLAG)).get(FLAG));
        Assert.assertEquals(Treatments.CONTROL, client.getTreatmentsByFlagSet(KEY, "set").get(FLAG));

        ArgumentCaptor<List> captor = ArgumentCaptor.forClass(List.class);
        Mockito.verify(impressionsManager, Mockito.times(3)).track(captor.capture());
        Mockito.verify(telemetry, Mockito.never()).recordException(Mockito.any(MethodEnum.class));
        assertImpression(captor.getAllValues().get(0), Labels.LS_NOT_READY, labelsEnabled);
        assertImpression(captor.getAllValues().get(1), Labels.LS_CAPACITY_EXCEEDED, labelsEnabled);
        assertImpression(captor.getAllValues().get(2), Labels.LS_ENGINE_MISSING, labelsEnabled);
    }

    private static EvaluatorImp.TreatmentLabelAndChangeNumber result(String label) {
        return new EvaluatorImp.TreatmentLabelAndChangeNumber(Treatments.CONTROL, label, 123L, null, true);
    }

    private static void assertImpression(List value, String label, boolean labelsEnabled) {
        DecoratedImpression impression = (DecoratedImpression) value.get(0);
        Assert.assertEquals(labelsEnabled ? label : null, impression.impression().appliedRule());
        Assert.assertTrue(impression.disabled());
    }
}
