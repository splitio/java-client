package io.split.engine.common;

import io.split.auth.TokenSource;
import io.split.client.RequestDecorator;
import io.split.client.largesegments.LargeSegmentHttpClient;
import io.split.service.SplitHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.junit.Test;
import org.mockito.Mockito;

public class SplitAPITest {

    @Test
    public void existingBuildSignatureStillClosesOriginalClients() throws Exception {
        SplitHttpClient http = Mockito.mock(SplitHttpClient.class);
        CloseableHttpClient sse = Mockito.mock(CloseableHttpClient.class);
        SplitAPI.build(http, sse, new RequestDecorator(null)).close();
        Mockito.verify(http).close();
        Mockito.verify(sse).close();
    }

    @Test
    public void closeAlsoOwnsLargeSegmentsClient() throws Exception {
        SplitHttpClient http = Mockito.mock(SplitHttpClient.class);
        CloseableHttpClient sse = Mockito.mock(CloseableHttpClient.class);
        CloseableHttpClient largeSegmentsApache = Mockito.mock(CloseableHttpClient.class);
        LargeSegmentHttpClient largeSegments = new LargeSegmentHttpClient(largeSegmentsApache,
                Mockito.mock(TokenSource.class));

        SplitAPI.build(http, sse, new RequestDecorator(null), largeSegments).close();

        Mockito.verify(http).close();
        Mockito.verify(sse).close();
        Mockito.verify(largeSegmentsApache).close();
    }
}
