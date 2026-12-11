package org.codingmatters.poom.ci.runners.pipeline;

import org.codingmatters.poom.ci.pipeline.api.PipelineGetResponse;
import org.codingmatters.poom.ci.pipeline.api.PipelinePatchRequest;
import org.codingmatters.poom.ci.pipeline.api.PipelinePatchResponse;
import org.codingmatters.poom.ci.pipeline.api.types.PipelineRunner;
import org.codingmatters.poom.ci.pipeline.api.types.PipelineTermination;
import org.codingmatters.poom.ci.pipeline.api.types.PipelineTrigger;
import org.codingmatters.poom.ci.pipeline.api.types.StageTermination;
import org.codingmatters.poom.ci.pipeline.client.PoomCIPipelineAPIClient;
import org.codingmatters.poom.ci.pipeline.descriptors.StageHolder;
import org.codingmatters.poom.ci.runners.pipeline.loggers.ClosableStageLogger;
import org.codingmatters.poom.ci.runners.pipeline.loggers.DirectStageLogger;
import org.codingmatters.poom.runner.JobProcessor;
import org.codingmatters.poom.runner.exception.FailedJobTerminationException;
import org.codingmatters.poom.runner.exception.JobProcessingException;
import org.codingmatters.poom.services.logging.CategorizedLogger;
import org.codingmatters.poom.services.support.Env;
import org.codingmatters.poomjobs.api.types.Job;
import org.codingmatters.poomjobs.api.types.job.Status;

import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

public class PipelineJobProcessor implements JobProcessor {
    static private CategorizedLogger log = CategorizedLogger.getLogger(PipelineJobProcessor.class);

    private final Job job;
    private final PipelineContext.PipelineContextProvider pipelineContextProvider;
    private final PipelineExecutor.PipelineExecutorProvider pipelineExecutorProvider;
    private final PoomCIPipelineAPIClient pipelineAPIClient;
    private final String runnerCallback;

    public PipelineJobProcessor(Job job, PipelineContext.PipelineContextProvider pipelineContextProvider, PipelineExecutor.PipelineExecutorProvider pipelineExecutorProvider, PoomCIPipelineAPIClient pipelineAPIClient) {
        this(job, pipelineContextProvider, pipelineExecutorProvider, pipelineAPIClient, null);
    }

    /**
     * @param runnerCallback URL de callback du runner (sa machine), inscrite sur la pipeline avec l'id du runner
     *                       que porte le job ; nulle, seul l'id est inscrit
     */
    public PipelineJobProcessor(Job job, PipelineContext.PipelineContextProvider pipelineContextProvider, PipelineExecutor.PipelineExecutorProvider pipelineExecutorProvider, PoomCIPipelineAPIClient pipelineAPIClient, String runnerCallback) {
        this.job = job;
        this.pipelineContextProvider = pipelineContextProvider;
        this.pipelineExecutorProvider = pipelineExecutorProvider;
        this.pipelineAPIClient = pipelineAPIClient;
        this.runnerCallback = runnerCallback;
    }

    @Override
    public Job process() throws JobProcessingException {
        String pipelineId = this.job.arguments().get(0);
        log.audit().info("starting pipeline {} execution", pipelineId);
        // sans statut RUNNING posé, la pipeline n'est pas clôturée ici (elle reste à son état)
        this.updatePipelineStatusToRunning(pipelineId);

        PipelineContext context = null;
        try {
            context = this.initializeContext(pipelineId);
        } catch (NotAPipelineContextException e) {
            log.info("ignoring job witch is not pointing to a pipeline context : {}", e.getMessage());
            // la pipeline, passée RUNNING, n'a rien à construire : elle est clôturée
            this.terminateWithoutContext(PipelineTermination.Exit.SUCCESS);
            return this.job
                    .withStatus(Status.builder().run(Status.Run.DONE).exit(Status.Exit.SUCCESS).build())
                    .withResult("not a pipeline context")
                    .withProcessing(this.job.processing().withFinished(LocalDateTime.now(ZoneOffset.UTC.normalized())));
        } catch (JobProcessingException | RuntimeException e) {
            // contexte impossible à préparer (checkout d'une branche supprimée, déclencheur illisible,
            // spécification de checkout mal formée...) : la pipeline, passée RUNNING, est clôturée en échec
            this.terminateWithoutContext(PipelineTermination.Exit.FAILURE);
            throw e;
        }

        // version du dépôt (flexio-flow), quand les sources en ont une ; sans effet sur la pipeline
        FlexioFlowVersion.read(context.sources()).ifPresent(version -> this.notifyVersion(pipelineId, version));

        PipelineExecutor executor = this.pipelineExecutorProvider.forContext(context);

        PipelineTermination.Exit status;
        try {
            try {
                this.initializeExecution(context, executor);
                status = this.executeStages(context, context.stages(), executor);
                if (status.equals(PipelineTermination.Exit.SUCCESS)) {
                    status = this.executeStages(context, context.onSuccessStages(), executor);
                } else {
                    this.executeStages(context, context.onErrorStages(), executor);
                }
            } finally {
                this.executeStages(context, context.cleanupStages(), executor);
            }
        } catch (JobProcessingException e) {
            log.audit().info("failed executing pipeline {}", context.pipelineId());
            this.notifyPipelineTerminationStatus(context, PipelineTermination.Exit.FAILURE);
            throw e;
        }

        log.audit().info("successfully executed pipeline {} with exit status {}", context.pipelineId(), status);
        this.notifyPipelineTerminationStatus(context, status);

        this.cleanup(context);

        return this.job
                .withStatus(Status.builder().run(Status.Run.DONE).exit(Status.Exit.SUCCESS).build())
                .withProcessing(this.job.processing().withFinished(LocalDateTime.now(ZoneOffset.UTC.normalized())));
    }

    /**
     * Appelé par le runner (poomjobs) pour un job resté en cours après l'arrêt brutal d'un runner :
     * la pipeline correspondante est marquée terminée en échec.
     */
    @Override
    public void terminateFailedJob(Job job) throws FailedJobTerminationException {
        String pipelineId = job.opt().arguments().get(0).orElse(null);
        if (pipelineId == null) {
            log.info("failed job {} has no pipeline id, nothing to terminate", job.id());
            return;
        }
        try {
            PipelinePatchResponse response = this.pipelineAPIClient.pipelines().pipeline().patch(req -> req
                    .pipelineId(pipelineId)
                    .payload(term -> term.exit(PipelineTermination.Exit.FAILURE))
            );
            if (!response.opt().status200().isPresent()) {
                throw new FailedJobTerminationException("failed terminating pipeline " + pipelineId + ", response was : " + response);
            }
        } catch (IOException e) {
            throw new FailedJobTerminationException("failed terminating pipeline " + pipelineId + ", cannot access pipeline service", e);
        }
    }

    private PipelineContext initializeContext(String pipelineId) throws JobProcessingException, NotAPipelineContextException {
        PipelineTrigger trigger = this.retrievePipelineTrigger(pipelineId);
        return this.createContext(pipelineId, trigger);
    }

    private void notifyVersion(String pipelineId, String version) {
        try {
            PipelinePatchResponse response = this.pipelineAPIClient.pipelines().pipeline().patch(PipelinePatchRequest.builder()
                    .pipelineId(pipelineId)
                    .payload(PipelineTermination.builder().run(PipelineTermination.Run.RUNNING).version(version).build())
                    .build());
            if (!response.opt().status200().isPresent()) {
                log.warn("couldn't set pipeline {} version to {}, response was : {}", pipelineId, version, response);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("couldn't set pipeline " + pipelineId + " version, cannot access pipeline service", e);
        }
    }

    /** Le runner qui exécute la pipeline : id lu dans le job (posé à sa réservation), callback de la machine ; null si aucun n'est connu. */
    private PipelineRunner runner() {
        String runnerId = this.job.opt().runner().runnerId().orElse(null);
        if (runnerId == null && this.runnerCallback == null) {
            return null;
        }
        return PipelineRunner.builder().id(runnerId).callback(this.runnerCallback).build();
    }

    private void updatePipelineStatusToRunning(String pipelineId) throws JobProcessingException {
        try {
            PipelinePatchResponse response = this.pipelineAPIClient.pipelines().pipeline().patch(PipelinePatchRequest.builder()
                    .pipelineId(pipelineId).payload(PipelineTermination.builder().run(PipelineTermination.Run.RUNNING).runner(this.runner()).build())
                    .build());
            if(! response.opt().status200().isPresent()) {
                throw new JobProcessingException("failed updating pipeline status to running, response was : " + response);
            }
        } catch (IOException e) {
            throw new JobProcessingException("failed updating pipeline status to running, cannot access pipeline service", e);
        }
    }

    private PipelineTrigger retrievePipelineTrigger(String pipelineId) throws JobProcessingException {
        log.audit().info("retrieving pipeline {} trigger", pipelineId);
        try {
            PipelineGetResponse response = this.pipelineAPIClient.pipelines().pipeline().get(req -> req.pipelineId(pipelineId));
            return response.opt().status200()
                    .payload().trigger()
                    .orElseThrow(() -> {
                        String errorToken = log.tokenized().error("while retrieving trigger for pipeline {}, got response : {}",
                                pipelineId, response);
                        return new JobProcessingException("couldn't retrieve pipeline trigger, see logs with " + errorToken);
                    });
        } catch (IOException e) {
            throw new JobProcessingException("failed accessing pipeline API", e);
        }
    }

    private PipelineContext createContext(String pipelineId, PipelineTrigger trigger) throws JobProcessingException, NotAPipelineContextException {
        try {
            return this.pipelineContextProvider.pipelineContext(pipelineId, trigger);
        } catch (IOException e) {
            String errorToken = log.personalData().tokenized().error("couldn't initialize pipeline context", e);
            throw new JobProcessingException("error initializing pipeline context, see logs with error-token=" + errorToken);
        }
    }

    private void initializeExecution(PipelineContext context, PipelineExecutor executor) throws JobProcessingException {
        try {
            executor.initialize();
            log.audit().info("pipeline {} executor initialized", context.pipelineId());
        } catch (IOException e) {
            String errorToken = log.personalData().tokenized().error(String.format(
                    "couldn't initialize pipeline %s execution",
                    context.pipelineId()),
                    e);
            throw new JobProcessingException("error initializing pipeline execution, see logs with error-token=" + errorToken);
        }
    }

    private PipelineTermination.Exit executeStages(PipelineContext context, StageHolder[] stages, PipelineExecutor executor) throws JobProcessingException {
        if(stages != null) {
            for (StageHolder stage : stages) {
                try {
                    if(executor.isExecutable(stage)) {
                        StageTermination.Exit status = this.executeStage(context, executor, stage);
                        if (status.equals(StageTermination.Exit.FAILURE)) {
                            return PipelineTermination.Exit.FAILURE;
                        }
                    } else {
                        log.info("stage {} ({}) is not executable : {}", stage.stage().name(), stage.type(), stage.stage().onlyWhen());
                    }
                } catch (PipelineExecutor.InvalidStageRestrictionException e) {
                    log.error(String.format("stage %s (%s) is not valid : %s", stage.stage().name(), stage.type(), stage.stage().onlyWhen()), e);
                    return PipelineTermination.Exit.FAILURE;
                }
            }
        }
        return PipelineTermination.Exit.SUCCESS;
    }

    private StageTermination.Exit executeStage(PipelineContext context, PipelineExecutor executor, StageHolder stage) throws JobProcessingException {
        log.audit().info("executing pipeline {} stage {}", context.pipelineId(), stage);
        try(ClosableStageLogger stageLogger = this.stageLogListener(context, stage)) {
            this.notifyStageExecutionStart(context, stage);
            StageTermination.Exit status = executor.execute(stage, stageLogger);
            this.notifyStageExecutionEnd(context, stage, status);
            return status;
        } catch (Exception e) {
            String errorToken = log.tokenized().error(String.format(
                    "error executing pipeline %s stage %s",
                    context.pipelineId(), stage),
                    e);
            throw new JobProcessingException("error executing pipeline stage, see logs with error-token=" + errorToken);
        }
    }

    private ClosableStageLogger stageLogListener(PipelineContext context, StageHolder stage) {
        if(Env.optional("LOG_TO_PIPELINE").orElse(new Env.Var("false")).asString().equals("true")) {
            return new DirectStageLogger(context.pipelineId(), stage, this.pipelineAPIClient);
        } else {
            return ClosableStageLogger.NOOP;
        }
    }

    private void notifyStageExecutionStart(PipelineContext context, StageHolder stage) throws JobProcessingException {
        try {
            this.pipelineAPIClient.pipelines().pipeline().pipelineStages().post(req -> req
                    .pipelineId(context.pipelineId())
                    .stageType(stage.type().name())
                    .payload(creation -> creation
                            .name(stage.stage().name())
                    )
            );
        } catch (IOException e) {
            String errorToken = log.tokenized().error(String.format(
                    "error notifying pipeline %s stage %s execution start",
                    context.pipelineId(), stage),
                    e);
            throw new JobProcessingException("error executing pipeline stage, see logs with error-token=" + errorToken);
        }
    }

    private void notifyStageExecutionEnd(PipelineContext context, StageHolder stage, StageTermination.Exit status) throws JobProcessingException {
        try {
            this.pipelineAPIClient.pipelines().pipeline().pipelineStages().pipelineStage().patch(req -> req
                    .pipelineId(context.pipelineId())
                    .stageType(stage.type().name())
                    .stageName(stage.stage().name())
                    .payload(term -> term.exit(status))
            );
        } catch (IOException e) {
            String errorToken = log.tokenized().error(String.format(
                    "error notifying pipeline %s stage %s execution start",
                    context.pipelineId(), stage),
                    e);
            throw new JobProcessingException("error executing pipeline stage, see logs with error-token=" + errorToken);
        }
    }

    /**
     * Clôture la pipeline du job quand aucun contexte de build n'a pu être préparé. Au mieux : un échec
     * est seulement journalisé, l'issue du job reste celle de la préparation du contexte.
     */
    private void terminateWithoutContext(PipelineTermination.Exit exit) {
        String pipelineId = this.job.opt().arguments().get(0).orElse(null);
        if (pipelineId == null) {
            return;
        }
        try {
            PipelinePatchResponse response = this.pipelineAPIClient.pipelines().pipeline().patch(req -> req
                    .pipelineId(pipelineId)
                    .payload(term -> term.exit(exit))
            );
            if (response.opt().status200().isPresent()) {
                log.audit().info("pipeline {} without build context terminated with exit status {}", pipelineId, exit);
            } else {
                log.error("failed terminating pipeline {} without build context, response was : {}", pipelineId, response);
            }
        } catch (IOException e) {
            log.error(String.format("failed terminating pipeline %s without build context, cannot access pipeline service", pipelineId), e);
        }
    }

    private void notifyPipelineTerminationStatus(PipelineContext context, PipelineTermination.Exit status) throws JobProcessingException {
        try {
            this.pipelineAPIClient.pipelines().pipeline().patch(req -> req
                    .pipelineId(context.pipelineId())
                    .payload(term -> term.exit(status))
            );
        } catch (IOException e) {
            String errorToken = log.tokenized().error(String.format(
                    "error notifying pipeline %s termination status %s",
                    context.pipelineId(), status),
                    e);
            throw new JobProcessingException("error executing pipeline, see logs with error-token=" + errorToken);
        }
    }

    private void cleanup(PipelineContext context) {
        log.info("deleting workspace : " + context.workspace());
        this.recursiveDelete(context.workspace());
        log.info("deleting sources : " + context.sources());
        this.recursiveDelete(context.sources());
    }

    private void recursiveDelete(File file) {
        if(file.isDirectory()) {
            for (File child : file.listFiles()) {
                this.recursiveDelete(child);
            }
        }
        file.delete();
    }
}
