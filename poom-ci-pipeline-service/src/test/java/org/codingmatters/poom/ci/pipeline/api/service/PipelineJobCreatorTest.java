package org.codingmatters.poom.ci.pipeline.api.service;

import com.fasterxml.jackson.core.JsonFactory;
import org.codingmatters.poom.ci.pipeline.api.PipelinesPostRequest;
import org.codingmatters.poom.ci.pipeline.api.PipelinesPostResponse;
import org.codingmatters.poom.ci.pipeline.api.service.handlers.AbstractPoomCITest;
import org.codingmatters.poom.ci.pipeline.api.types.Pipeline;
import org.codingmatters.poom.ci.pipeline.api.types.PipelineTrigger;
import org.codingmatters.poomjobs.api.JobCollectionPostResponse;
import org.codingmatters.poomjobs.api.JobCollectionPostRequest;
import org.codingmatters.poomjobs.client.PoomjobsJobRegistryAPIClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThat;

public class PipelineJobCreatorTest extends AbstractPoomCITest {

    static private final Pipeline PIPELINE = Pipeline.builder().id("p-1")
            .trigger(t -> t.type(PipelineTrigger.Type.GITHUB_PUSH).triggerId("t").name("n")).build();
    static private final List<Duration> FAST = List.of(Duration.ofMillis(10), Duration.ofMillis(20), Duration.ofMillis(40), Duration.ofMillis(80));

    /** Une issue par appel : une IOException ou une réponse, la dernière est répétée. */
    private final List<Object> script = new ArrayList<>();
    private final List<JobCollectionPostRequest> calls = new CopyOnWriteArrayList<>();
    private PipelineJobCreator creator;

    private PoomjobsJobRegistryAPIClient fakeClient() {
        return () -> (PoomjobsJobRegistryAPIClient.JobCollection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class[]{PoomjobsJobRegistryAPIClient.JobCollection.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("post")) throw new UnsupportedOperationException(method.getName());
                    JobCollectionPostRequest request;
                    if (args[0] instanceof JobCollectionPostRequest) {
                        request = (JobCollectionPostRequest) args[0];
                    } else {
                        JobCollectionPostRequest.Builder b = JobCollectionPostRequest.builder();
                        ((java.util.function.Consumer<JobCollectionPostRequest.Builder>) args[0]).accept(b);
                        request = b.build();
                    }
                    int index;
                    synchronized (calls) {
                        calls.add(request);
                        index = calls.size() - 1;
                    }
                    Object outcome = script.get(Math.min(index, script.size() - 1));
                    if (outcome instanceof IOException) throw (IOException) outcome;
                    return outcome;
                });
    }

    static private JobCollectionPostResponse r201() {
        return JobCollectionPostResponse.builder().status201(s -> s.location("OK")).build();
    }
    static private JobCollectionPostResponse r500() {
        return JobCollectionPostResponse.builder().status500(s -> s.payload(e -> e.token("t"))).build();
    }
    static private JobCollectionPostResponse r400() {
        return JobCollectionPostResponse.builder().status400(s -> s.payload(e -> e.token("t"))).build();
    }

    @Before
    public void setUp() throws Exception {
        super.setUp();
        this.creator = new PipelineJobCreator(this.fakeClient(), FAST);
    }

    @After
    public void closeCreator() {
        this.creator.close();
    }

    @Test
    public void defaultsAreFiveAttemptsWithDoublingDelays() {
        assertThat(PipelineJobCreator.DEFAULT_RETRY_DELAYS, is(List.of(
                Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8))));
        assertThat(new PipelineJobCreator(this.fakeClient()).maxAttempts(), is(5));
    }

    @Test
    public void given500ThenCreated__whenCreatingJob__thenSecondAttemptSucceeds() throws Exception {
        script.add(r500());
        script.add(r201());
        this.creator.createJob(PIPELINE);

        eventually.assertThat(() -> calls.size(), is(2));
        Thread.sleep(300);
        assertThat(calls.size(), is(2));
        assertThat(calls.get(1).payload().arguments().toArray(), is(new String[]{"p-1"}));
        assertThat(calls.get(1).payload().name(), is("github-push-pipeline"));
    }

    @Test
    public void givenIOExceptionThenCreated__whenCreatingJob__thenSecondAttemptSucceeds() throws Exception {
        script.add(new IOException("connection refused"));
        script.add(r201());
        this.creator.createJob(PIPELINE);

        eventually.assertThat(() -> calls.size(), is(2));
        Thread.sleep(300);
        assertThat(calls.size(), is(2));
    }

    @Test
    public void given400__whenCreatingJob__thenNoRetry() throws Exception {
        script.add(r400());
        script.add(r201());
        this.creator.createJob(PIPELINE);

        eventually.assertThat(() -> calls.size(), is(1));
        Thread.sleep(300);
        assertThat(calls.size(), is(1));
    }

    @Test
    public void givenAlways500__whenCreatingJob__thenExactlyFiveAttemptsThenGivesUp() throws Exception {
        script.add(r500());
        this.creator.createJob(PIPELINE);

        eventually.assertThat(() -> calls.size(), is(5));
        Thread.sleep(500);
        assertThat(calls.size(), is(5));
    }

    @Test
    public void givenJobRegistryAlwaysDown__whenPipelinePosted__thenHttpResponseDoesNotWaitForRetries() throws Exception {
        script.add(r500());
        // délais d'une seconde chacun : 4 s de tentatives au minimum
        try (PoomCIPipelinesApi api = new PoomCIPipelinesApi(this.repository(), "/", new JsonFactory(), this.fakeClient(),
                List.of(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1)))) {
            long start = System.currentTimeMillis();
            PipelinesPostResponse response = api.handlers().pipelinesPostHandler().apply(PipelinesPostRequest.builder()
                    .payload(trigger -> trigger.name("pipeline").type(PipelineTrigger.Type.GITHUB_PUSH).triggerId("trigger-id"))
                    .build());
            long elapsed = System.currentTimeMillis() - start;

            assertThat(response.opt().status201().isPresent(), is(true));
            assertThat("elapsed " + elapsed, elapsed < 900, is(true));
            eventually.assertThat(() -> calls.size() >= 1, is(true));
            assertThat("retries still pending when response returned", calls.size() < 5, is(true));
        }
    }
}
