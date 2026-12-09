package org.codingmatters.poom.ci.pipeline.api.service;

import org.codingmatters.poom.ci.pipeline.api.types.Pipeline;
import org.codingmatters.poom.services.logging.CategorizedLogger;
import org.codingmatters.poomjobs.api.JobCollectionPostResponse;
import org.codingmatters.poomjobs.client.PoomjobsJobRegistryAPIClient;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Création du job d'un pipeline dans le job registry, avec tentatives bornées et délais croissants.
 * Le traitement est asynchrone : l'appelant (thread de la requête HTTP) n'attend jamais les tentatives.
 */
public class PipelineJobCreator implements AutoCloseable {
    static private final CategorizedLogger log = CategorizedLogger.getLogger(PipelineJobCreator.class);

    /** Délais entre tentatives : 5 tentatives au total. */
    static public final List<Duration> DEFAULT_RETRY_DELAYS = List.of(
            Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8)
    );
    static private final long TERMINATION_WAIT_SECONDS = 30L;

    private final PoomjobsJobRegistryAPIClient jobRegistryAPIClient;
    private final List<Duration> retryDelays;
    private final ScheduledThreadPoolExecutor executor;

    public PipelineJobCreator(PoomjobsJobRegistryAPIClient jobRegistryAPIClient) {
        this(jobRegistryAPIClient, DEFAULT_RETRY_DELAYS);
    }

    /**
     * @param retryDelays délai avant chaque nouvelle tentative, le nombre de tentatives est donc retryDelays.size() + 1
     */
    public PipelineJobCreator(PoomjobsJobRegistryAPIClient jobRegistryAPIClient, List<Duration> retryDelays) {
        this.jobRegistryAPIClient = jobRegistryAPIClient;
        this.retryDelays = List.copyOf(retryDelays);
        this.executor = new ScheduledThreadPoolExecutor(2, runnable -> {
            Thread thread = new Thread(runnable, "pipeline-job-creator");
            thread.setDaemon(true);
            return thread;
        });
        this.executor.setRemoveOnCancelPolicy(true);
        // les tentatives déjà planifiées sont menées à terme à l'arrêt
        this.executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(true);
    }

    public int maxAttempts() {
        return this.retryDelays.size() + 1;
    }

    /** Planifie la création du job, retourne immédiatement. */
    public void createJob(Pipeline pipeline) {
        try {
            this.executor.execute(() -> this.attempt(pipeline, 1));
        } catch (RejectedExecutionException e) {
            log.error(String.format("[GRAVE] job creation not scheduled for pipeline %s, service is stopping, pipeline stays PENDING and must be relaunched", pipeline.id()), e);
        }
    }

    private void attempt(Pipeline pipeline, int attempt) {
        String failure;
        boolean retryable;
        try {
            JobCollectionPostResponse response = this.post(pipeline);
            if (response.opt().status201().isPresent()) {
                if (attempt > 1) {
                    log.info("job created for pipeline {} after {} attempts", pipeline.id(), attempt);
                }
                log.audit().info("successfully created job for pipeline {}", pipeline.id());
                return;
            }
            failure = "response : " + response;
            retryable = this.retryable(response);
            if (!retryable) {
                log.error("error while posting job for pipeline {}, response is not retryable, giving up : {}", pipeline.id(), response);
                return;
            }
        } catch (IOException e) {
            failure = "IOException : " + e;
            log.warn(String.format("attempt %s/%s : error while calling job registry for pipeline %s", attempt, this.maxAttempts(), pipeline.id()), e);
            this.retryOrGiveUp(pipeline, attempt, failure);
            return;
        } catch (RuntimeException e) {
            // ne jamais laisser mourir silencieusement la tâche
            failure = "unexpected error : " + e;
            log.warn(String.format("attempt %s/%s : unexpected error while posting job for pipeline %s", attempt, this.maxAttempts(), pipeline.id()), e);
            this.retryOrGiveUp(pipeline, attempt, failure);
            return;
        }
        log.warn("attempt {}/{} : failed to post job for pipeline {} : {}", attempt, this.maxAttempts(), pipeline.id(), failure);
        this.retryOrGiveUp(pipeline, attempt, failure);
    }

    private void retryOrGiveUp(Pipeline pipeline, int attempt, String failure) {
        if (attempt >= this.maxAttempts()) {
            this.giveUp(pipeline, attempt, failure);
            return;
        }
        Duration delay = this.retryDelays.get(attempt - 1);
        try {
            this.executor.schedule(() -> this.attempt(pipeline, attempt + 1), delay.toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            this.giveUp(pipeline, attempt, "retry not scheduled (stopping) after " + failure);
        }
    }

    private void giveUp(Pipeline pipeline, int attempts, String failure) {
        log.error("[GRAVE] no job created for pipeline {} after {} attempts, pipeline stays PENDING and must be relaunched. last failure : {}",
                pipeline.id(), attempts, failure);
    }

    private JobCollectionPostResponse post(Pipeline pipeline) throws IOException {
        String name = pipeline.trigger().type().name().toLowerCase().replaceAll("_", "-") + "-pipeline";
        return this.jobRegistryAPIClient.jobCollection().post(req -> req
                .accountId("poom-ci")
                .payload(jobCreation -> jobCreation
                        .category("poom-ci")
                        .name(name)
                        .arguments(pipeline.id())
                )
        );
    }

    /** Pas de réponse exploitable ou 5xx : on réessaie. 4xx : la requête est en cause, inutile de réessayer. */
    private boolean retryable(JobCollectionPostResponse response) {
        return !(response.opt().status400().isPresent()
                || response.opt().status401().isPresent()
                || response.opt().status403().isPresent()
                || response.opt().status404().isPresent()
                || response.opt().status405().isPresent());
    }

    @Override
    public void close() {
        this.executor.shutdown();
        try {
            if (!this.executor.awaitTermination(TERMINATION_WAIT_SECONDS, TimeUnit.SECONDS)) {
                int pending = this.executor.shutdownNow().size();
                log.error("[GRAVE] job creator stopped with {} pending job creation(s) abandoned, some pipelines may stay PENDING and must be relaunched", pending);
            }
        } catch (InterruptedException e) {
            this.executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
