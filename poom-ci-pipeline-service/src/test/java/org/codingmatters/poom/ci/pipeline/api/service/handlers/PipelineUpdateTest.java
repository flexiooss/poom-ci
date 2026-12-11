package org.codingmatters.poom.ci.pipeline.api.service.handlers;

import org.codingmatters.poom.ci.pipeline.api.PipelinePatchRequest;
import org.codingmatters.poom.ci.pipeline.api.PipelinePatchResponse;
import org.codingmatters.poom.ci.pipeline.api.pipelinepatchresponse.Status200;
import org.codingmatters.poom.ci.pipeline.api.types.Pipeline;
import org.codingmatters.poom.ci.pipeline.api.types.PipelineTermination;
import org.codingmatters.poom.ci.pipeline.api.types.pipeline.Status;
import org.codingmatters.poom.services.domain.entities.Entity;
import org.junit.Before;
import org.junit.Test;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThat;
import static org.junit.Assert.assertTrue;

public class PipelineUpdateTest extends AbstractPoomCITest {

    private PipelineUpdate handler;

    private String runningPipelineId;
    private String donePipelineId;

    @Before
    public void setUp() throws Exception {
        super.setUp();
        handler = new PipelineUpdate(this.repository());
        Entity<Pipeline> pipe = this.repository().pipelineRepository().create(Pipeline.builder()
                .status(Status.builder()
                        .run(Status.Run.RUNNING)
                        .triggered(LocalDateTime.now(ZoneOffset.UTC.normalized()).minus(10, ChronoUnit.MINUTES))
                        .build())
                .build());
        pipe = this.repository().pipelineRepository().update(pipe, pipe.value().withId(pipe.id()));
        this.runningPipelineId = pipe.id();

        pipe = this.repository().pipelineRepository().create(Pipeline.builder()
                .status(Status.builder()
                        .run(Status.Run.DONE)
                        .exit(Status.Exit.SUCCESS)
                        .triggered(LocalDateTime.now(ZoneOffset.UTC.normalized()).minus(10, ChronoUnit.MINUTES))
                        .finished(LocalDateTime.now(ZoneOffset.UTC.normalized()).minus(5, ChronoUnit.MINUTES))
                        .build())
                .build());
        pipe = this.repository().pipelineRepository().update(pipe, pipe.value().withId(pipe.id()));
        this.donePipelineId = pipe.id();
    }

    @Test
    public void givenPipelineIsRunning__whenPatchingRunningWithVersion__thenVersionStored() throws Exception {
        Status200 response = this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId(this.runningPipelineId)
                .payload(termination -> termination.run(PipelineTermination.Run.RUNNING).version("1.9.0-dev"))
                .build())
                .opt().status200()
                .orElseThrow(() -> new AssertionError("should have a 200"));

        assertThat(response.payload().version(), is("1.9.0-dev"));
        assertThat(response.payload().status().run(), is(Status.Run.RUNNING));
        assertThat(this.repository().pipelineRepository().retrieve(this.runningPipelineId).value().version(), is("1.9.0-dev"));
    }

    @Test
    public void givenPipelineHasVersion__whenTerminating__thenVersionKept() throws Exception {
        Entity<Pipeline> pipe = this.repository().pipelineRepository().retrieve(this.runningPipelineId);
        this.repository().pipelineRepository().update(pipe, pipe.value().withVersion("1.8.0"));

        Status200 response = this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId(this.runningPipelineId)
                .payload(termination -> termination.exit(PipelineTermination.Exit.SUCCESS))
                .build())
                .opt().status200()
                .orElseThrow(() -> new AssertionError("should have a 200"));

        assertThat(response.payload().version(), is("1.8.0"));
        assertThat(this.repository().pipelineRepository().retrieve(this.runningPipelineId).value().version(), is("1.8.0"));
    }

    @Test
    public void givenPipelineIsRunning__whenPatchingRunningWithRunner__thenRunnerStored() throws Exception {
        Status200 response = this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId(this.runningPipelineId)
                .payload(termination -> termination.run(PipelineTermination.Run.RUNNING)
                        .runner(runner -> runner.id("runner-1").callback("http://10.0.0.1:56859")))
                .build())
                .opt().status200()
                .orElseThrow(() -> new AssertionError("should have a 200"));

        assertThat(response.payload().runner().id(), is("runner-1"));
        assertThat(response.payload().runner().callback(), is("http://10.0.0.1:56859"));
        assertThat(this.repository().pipelineRepository().retrieve(this.runningPipelineId).value().runner().callback(), is("http://10.0.0.1:56859"));
    }

    @Test
    public void givenPipelineHasRunner__whenTerminating__thenRunnerKept() throws Exception {
        Entity<Pipeline> pipe = this.repository().pipelineRepository().retrieve(this.runningPipelineId);
        this.repository().pipelineRepository().update(pipe, pipe.value().withRunner(
                org.codingmatters.poom.ci.pipeline.api.types.PipelineRunner.builder().id("runner-1").callback("http://10.0.0.1:56859").build()));

        Status200 response = this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId(this.runningPipelineId)
                .payload(termination -> termination.exit(PipelineTermination.Exit.SUCCESS))
                .build())
                .opt().status200()
                .orElseThrow(() -> new AssertionError("should have a 200"));

        assertThat(response.payload().runner().id(), is("runner-1"));
        assertThat(this.repository().pipelineRepository().retrieve(this.runningPipelineId).value().runner().id(), is("runner-1"));
    }

    @Test
    public void givenPipelineIsRunning__whenPatching__thenStatusUpdated() {
        Status200 response = this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId(this.runningPipelineId)
                .payload(termination -> termination.exit(PipelineTermination.Exit.SUCCESS))
                .build())
                .opt().status200()
                .orElseThrow(() -> new AssertionError("should have a 200"));

        assertThat(response.payload().id(), is(this.runningPipelineId));
        assertThat(response.payload().status().run(), is(Status.Run.DONE));
        assertThat(response.payload().status().exit(), is(Status.Exit.SUCCESS));
        assertThat(response.payload().status().finished(), is(notNullValue()));
        assertTrue(response.payload().status().triggered().isBefore(response.payload().status().finished()));
    }


    @Test
    public void givenPipelineIsPending__whenPatchingWithRunStatus__thenStatusUpdated() {
        PipelinePatchResponse resp = this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId(this.runningPipelineId)
                .payload(termination -> termination.run(PipelineTermination.Run.RUNNING))
                .build());
        Status200 response = resp
                .opt().status200()
                .orElseThrow(() -> new AssertionError("should have a 200 : " + resp));

        assertThat(response.payload().id(), is(this.runningPipelineId));
        assertThat(response.payload().status().run(), is(Status.Run.RUNNING));
        assertThat(response.payload().status().exit(), is(nullValue()));
        assertThat(response.payload().status().finished(), is(notNullValue()));
        assertTrue(response.payload().status().triggered().isBefore(response.payload().status().finished()));
    }

    @Test
    public void givenPipelineIsNotRunning__whenPatching__theIllegalResourceChange() {
        this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId(this.donePipelineId)
                .payload(termination -> termination.exit(PipelineTermination.Exit.FAILURE))
                .build()).opt().status400()
                .orElseThrow(() -> new AssertionError("should have a 400"));
    }

    @Test
    public void givenPipelineDoesntExist__whenPatching__thenResourceNotFound() {
        this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId("not-found-pipeline")
                .payload(termination -> termination.exit(PipelineTermination.Exit.FAILURE))
                .build()).opt().status404()
                .orElseThrow(() -> new AssertionError("should have a 404"));
    }

    @Test
    public void givenPipelineIsRunning__whenPatchingWithoutExitStatusOrRunStatus__thenIllegalResourceChange() {
        PipelinePatchResponse response = this.handler.apply(PipelinePatchRequest.builder()
                .pipelineId(this.runningPipelineId)
                .payload(PipelineTermination.builder().build())
                .build());
        response
                .opt().status400()
                .orElseThrow(() -> new AssertionError("should have a 400 : " + response));
    }
}