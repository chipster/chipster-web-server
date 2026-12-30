package fi.csc.chipster.scheduler;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory;
import org.glassfish.jersey.server.ResourceConfig;

import fi.csc.chipster.auth.AuthenticationClient;
import fi.csc.chipster.auth.model.Role;
import fi.csc.chipster.comp.JobState;
import fi.csc.chipster.rest.AdminResource;
import fi.csc.chipster.rest.Config;
import fi.csc.chipster.rest.JerseyStatisticsSource;
import fi.csc.chipster.rest.LogType;
import fi.csc.chipster.rest.RestUtils;
import fi.csc.chipster.rest.ServerComponent;
import fi.csc.chipster.rest.StatusSource;
import fi.csc.chipster.scheduler.bash.BashJobScheduler;
import fi.csc.chipster.scheduler.resource.SchedulerResource;
import fi.csc.chipster.servicelocator.ServiceLocatorClient;
import fi.csc.chipster.sessiondb.RestException;
import fi.csc.chipster.sessiondb.SessionDbClient;
import fi.csc.chipster.sessiondb.SessionDbClient.SessionEventListener;
import fi.csc.chipster.sessiondb.SessionDbTopicConfig;
import fi.csc.chipster.sessiondb.model.Job;
import fi.csc.chipster.sessiondb.model.SessionEvent;
import fi.csc.chipster.sessiondb.model.SessionEvent.EventType;
import fi.csc.chipster.sessiondb.model.SessionEvent.ResourceType;
import fi.csc.chipster.toolbox.ToolboxClientComp;
import fi.csc.chipster.toolbox.ToolboxTool;
import fi.csc.chipster.toolbox.runtime.Runtime;
import jakarta.servlet.ServletException;

public class Scheduler implements SessionEventListener, StatusSource, JobSchedulerCallback, ServerComponent {

    private Logger logger = LogManager.getLogger();

    private static final String CONF_GET_JOBS_FROM_DB = "scheduler-get-jobs-from-db";

    public static final String CONF_WAIT_TIMEOUT = "scheduler-wait-timeout";
    public static final String CONF_WAIT_RUNNABLE_TIMEOUT = "scheduler-wait-runnable-timeout";
    public static final String CONF_HEARTBEAT_LOST_TIMEOUT = "scheduler-heartbeat-lost-timeout";
    public static final String CONF_JOB_TIMER_INTERVAL = "scheduler-job-timer-interval";
    public static final String CONF_MAX_SCHEDULED_AND_RUNNING_SLOTS_PER_USER = "scheduler-max-scheduled-and-running-slots-per-user";
    public static final String CONF_MAX_SCHEDULED_AND_RUNNING_STORAGE_PER_USER = "scheduler-max-scheduled-and-running-storage-per-user";
    public static final String CONF_MAX_NEW_SLOTS_PER_USER = "scheduler-max-new-slots-per-user";
    public static final String CONF_DEFAULT_STORAGE_PER_JOB = "scheduler-default-storage-per-job";
    public static final String CONF_PREFERRED_MAX_SLOTS_PER_JOB = "scheduler-preferred-max-slots-per-job";
    public static final String CONF_PREFERRED_MAX_STORAGE_PER_JOB = "scheduler-preferred-max-storage-per-job";

    @SuppressWarnings("unused")
    private String serviceId;
    private Config config;

    private AuthenticationClient authService;
    private ServiceLocatorClient serviceLocator;
    private SessionDbClient sessionDbClient;
    private ToolboxClientComp toolbox;

    private long jobTimerInterval;
    private int maxScheduledAndRunningSlotsPerUser;
    private int maxScheduledAndRunningStoragePerUser;
    private int maxNewSlotsPerUser;
    private long waitRunnableTimeout;

    private Timer jobTimer;
    private SchedulerJobs jobs = new SchedulerJobs();
    private HttpServer adminServer;

    private BashJobScheduler bashJobScheduler;

    private long heartbeatLostTimeout;

    private long waitTimeout;
    /** Set while rescheduleNewJobs() runs, see there */
    private boolean rescheduling = false;
    /**
     * Set by schedule() when the session-db fails, cleared and checked by
     * rescheduleNewJobs(), see there
     */
    private boolean sessionDbFailed = false;

    /**
     * A scheduled job that the job scheduler hasn't accepted in this many times
     * scheduler-wait-timeout is put back in the queue
     */
    private static final int SCHEDULED_TIMEOUT_FACTOR = 5;

    private boolean getJobsFromDb;

    private HttpServer httpServer;

    public Scheduler(Config config) {
        this.config = config;
    }

    public void startServer()
            throws ServletException, InterruptedException, RestException, IOException {

        String username = Role.SCHEDULER;
        String password = config.getPassword(username);

        this.waitRunnableTimeout = config.getLong(CONF_WAIT_RUNNABLE_TIMEOUT);
        this.jobTimerInterval = config.getLong(CONF_JOB_TIMER_INTERVAL) * 1000;
        this.heartbeatLostTimeout = config.getLong(CONF_HEARTBEAT_LOST_TIMEOUT);
        this.maxScheduledAndRunningSlotsPerUser = config
                .getInt(CONF_MAX_SCHEDULED_AND_RUNNING_SLOTS_PER_USER);
        this.maxScheduledAndRunningStoragePerUser = config
                .getInt(CONF_MAX_SCHEDULED_AND_RUNNING_STORAGE_PER_USER);
        this.maxNewSlotsPerUser = config.getInt(CONF_MAX_NEW_SLOTS_PER_USER);
        this.waitTimeout = config.getLong(CONF_WAIT_TIMEOUT);
        this.getJobsFromDb = config.getBoolean(CONF_GET_JOBS_FROM_DB);

        logger.info("runnable jobs can wait " + waitRunnableTimeout + " seconds in queue");
        logger.info("check jobs every " + jobTimerInterval / 1000 + " second(s)");
        logger.info("remove job if heartbeat is lost for " + heartbeatLostTimeout + " seconds");
        logger.info("max scheduled and running slots: " + maxScheduledAndRunningSlotsPerUser);
        logger.info("max slots in queue per user: " + maxNewSlotsPerUser);
        logger.info("a scheduled job is put back in the queue if the job scheduler hasn't accepted it in "
                + waitTimeout * SCHEDULED_TIMEOUT_FACTOR + " seconds");

        this.serviceLocator = new ServiceLocatorClient(config);
        this.authService = new AuthenticationClient(serviceLocator, username, password, Role.SERVER);
        this.serviceLocator.setCredentials(authService.getCredentials());
        String toolboxUrl = this.serviceLocator.getInternalUri(Role.TOOLBOX);
        this.toolbox = new ToolboxClientComp(toolboxUrl);

        this.sessionDbClient = new SessionDbClient(serviceLocator, authService.getCredentials(), Role.SERVER);

        logger.info("start " + BashJobScheduler.class.getSimpleName());
        this.bashJobScheduler = new BashJobScheduler(this, this.sessionDbClient, this.serviceLocator, config);

        // the job events need the job scheduler
        this.sessionDbClient.subscribe(SessionDbTopicConfig.ALL_JOBS_TOPIC, this, "scheduler-job-listener");

        if (this.getJobsFromDb) {
            logger.info("getting unfinished jobs from the session-db");
            getStateFromDb();
        } else {
            logger.info("getting unfinished jobs from the session-db is disabled");
        }

        // start checking job timeouts only after all running jobs have had a chance to
        // report their heartbeat (when scheduler is restarted)
        long jobTimerStartDelay = Math.max(
                this.jobTimerInterval,
                this.bashJobScheduler.getHeartbeatInterval())
                + 1000;

        this.jobTimer = new Timer("job timer", true);
        this.jobTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                // catch exceptions to keep the timer running
                try {
                    handleJobTimer();
                } catch (Exception e) {
                    logger.error("error in job timer", e);
                }
            }
        }, jobTimerStartDelay, jobTimerInterval);

        logger.info("starting scheduler API server");

        JerseyStatisticsSource jerseyStatisticsSource = null;

        final ResourceConfig rc = RestUtils.getDefaultResourceConfig(this.serviceLocator)
                .register(new SchedulerResource(config));

        // this must be called before the server is started, otherwise throws an
        // IllegalStateException
        jerseyStatisticsSource = RestUtils.createJerseyStatisticsSource(rc);

        // create and start a new instance of grizzly http server
        // exposing the Jersey application at BASE_URI
        URI baseUri = URI.create(config.getBindUrl(Role.SCHEDULER));
        this.httpServer = GrizzlyHttpServerFactory.createHttpServer(baseUri, rc, false);
        RestUtils.configureGrizzlyThreads(httpServer, Role.SCHEDULER, false, config);
        RestUtils.configureGrizzlyRequestLog(this.httpServer, Role.SCHEDULER, LogType.API);

        jerseyStatisticsSource.collectConnectionStatistics(httpServer);

        httpServer.start();
        logger.info("scheduler service running at " + baseUri);

        logger.info("starting the admin rest server");

        AdminResource adminResource = new AdminResource(config, this);

        this.adminServer = RestUtils.startAdminServer(
                adminResource,
                null, Role.SCHEDULER,
                config, authService, this.serviceLocator);

        logger.info("scheduler is up and running");
    }

    /**
     * Get unfinished jobs from the session-db
     * 
     * The unfinished jobs in the db are always in NEW or RUNNING state. The
     * SCHEDULED state isn't updated to the db, because changing state so fast would
     * cause only more harm.
     * 
     * @throws RestException
     */
    private void getStateFromDb() throws RestException {
        synchronized (jobs) {

            // all these need to be rescheduled
            List<IdPair> newDbJobs = sessionDbClient.getJobs(JobState.NEW);
            List<IdPair> waitingDbJobs = sessionDbClient.getJobs(JobState.WAITING);

            newDbJobs.addAll(waitingDbJobs);

            if (!newDbJobs.isEmpty()) {
                logger.info("found " + newDbJobs.size() + " waiting jobs from the session-db");
                for (IdPair idPair : newDbJobs) {
                    try {
                        Job job = sessionDbClient.getJob(idPair.getSessionId(), idPair.getJobId());
                        ToolboxTool tool = this.toolbox.getTool(job.getToolId());

                        if (tool == null) {
                            logger.warn("cannot schedule job " + idPair + ", tool not found: " + job.getToolId());
                            this.expire(idPair, "tool not found", null);
                            continue;
                        }

                        Runtime runtime = this.toolbox.getRuntime(tool.getRuntime());

                        if (runtime == null) {
                            logger.warn("cannot schedule job " + idPair + ", runtime not found: " + tool.getRuntime());
                            this.expire(idPair, "runtime not found", null);
                            continue;
                        }

                        SchedulerJob schedulerJob = jobs.addNewJob(
                                new IdPair(idPair.getSessionId(), idPair.getJobId()),
                                job.getCreatedBy(),
                                getSlots(job, tool),
                                getStorage(job, tool),
                                tool,
                                runtime);
                        schedule(idPair, schedulerJob);
                    } catch (RestException | IOException e) {
                        logger.error("could not add a new job " + asShort(idPair.getJobId()), e);
                    }
                }
            }

            // these should be scheduled already. Wait to complete (or timeout)
            List<IdPair> scheduledDbJobs = sessionDbClient.getJobs(JobState.SCHEDULED);
            List<IdPair> runningDbJobs = sessionDbClient.getJobs(JobState.RUNNING);

            runningDbJobs.addAll(scheduledDbJobs);

            if (!runningDbJobs.isEmpty()) {
                logger.info("found " + runningDbJobs.size() + " running jobs from the session-db");
                for (IdPair idPair : runningDbJobs) {
                    try {
                        Job job = sessionDbClient.getJob(idPair.getSessionId(), idPair.getJobId());
                        ToolboxTool tool = this.toolbox.getTool(job.getToolId());

                        if (tool == null) {
                            logger.warn("cannot schedule job " + idPair + ", tool not found: " + job.getToolId());
                            this.expire(idPair, "tool not found", null);
                            continue;
                        }

                        Runtime runtime = this.toolbox.getRuntime(tool.getRuntime());

                        if (runtime == null) {
                            logger.warn("cannot schedule job " + idPair + ", runtime not found: " + tool.getRuntime());
                            this.expire(idPair, "runtime not found", null);
                            continue;
                        }

                        int slots = getSlots(job, tool);
                        Integer storage = getStorage(job, tool);

                        jobs.addRunningJob(idPair, job.getCreatedBy(), slots, storage, tool, runtime);
                        this.bashJobScheduler.addRunningJob(idPair, slots, storage, tool, runtime);
                    } catch (RestException | IOException e) {
                        logger.error("could add a running job " + asShort(idPair.getJobId()), e);
                    }
                }
            }
        }
    }

    private int getSlots(Job job, ToolboxTool tool) {

        if (job.getSlotLimit() != null && job.getSlotLimit() > 0) {
            logger.info("client requested slots: " + job.getSlotLimit());
            return job.getSlotLimit();

        } else {

            if (tool == null) {
                logger.info("tried to get the slot count of tool " + job.getToolId()
                        + " from toolbox but the tool was not found, default to 1");
                return 1;

            } else {
                Integer toolSlots = tool.getSadlDescription().getSlotCount();

                if (toolSlots == null) {
                    logger.info("tool " + job.getToolId() + " slots is null, default to 1");
                    return 1;
                } else {
                    return toolSlots;
                }
            }
        }
    }

    private Integer getStorage(Job job, ToolboxTool tool) {

        Integer storage = null;

        if (job.getStorageLimit() != null && job.getStorageLimit() > 0) {
            // bytes in Job, GiB in SchedulerJob
            storage = (int) (job.getStorageLimit() / (1024. * 1024 * 1024));
            logger.info("client requested storage: " + storage);
        } else {

            if (tool == null) {
                logger.info("tried to get the amount of storage in tool " + job.getToolId()
                        + " from toolbox but the tool was not found");
            } else {

                storage = tool.getSadlDescription().getStorage();
            }
        }

        return storage;
    }

    /**
     * Main method.
     * 
     * @param args
     * @throws Exception
     */
    public static void main(String[] args) throws Exception {

        Scheduler server = new Scheduler(new Config());
        try {
            server.startServer();
        } catch (Exception e) {
            System.err.println("scheduler startup failed, exiting");
            e.printStackTrace(System.err);
            server.close();
            System.exit(1);
        }
    }

    public void close() {

        try {
            // close websocket first, see ServerLauncher.stop()
            sessionDbClient.close();
        } catch (IOException e) {
            logger.warn("failed to stop the session-db client", e);
        }

        authService.close();

        RestUtils.shutdown("scheduler-admin", adminServer);
        RestUtils.shutdown("scheduler", httpServer);
    }

    @Override
    public void onEvent(SessionEvent e) {
        logger.debug("received a job event: " + e.getResourceType() + " " + e.getType());
        try {
            if (e.getResourceType() == ResourceType.JOB) {
                handleDbEvent(e, new IdPair(e.getSessionId(), e.getResourceId()));
            }
        } catch (Exception ex) {
            logger.error("error when handling a session event", ex);
        }
    }

    /**
     * React to events from the session-db
     * 
     * @param e
     * @param jobIdPair
     * @throws RestException
     */
    private void handleDbEvent(SessionEvent e, IdPair jobIdPair) throws RestException {

        // get the job and tool before taking the lock
        Job job = null;
        ToolboxTool tool = null;
        Runtime runtime = null;

        if (EventType.CREATE == e.getType() || EventType.UPDATE == e.getType()) {
            try {
                job = sessionDbClient.getJob(e.getSessionId(), e.getResourceId());
            } catch (RestException err) {
                logger.error("received a " + e.getType() + " event of job " + asShort(e.getResourceId())
                        + ", but couldn't get it from session-db", e);
                return;
            }
        }

        if (EventType.CREATE == e.getType()) {
            try {
                tool = this.toolbox.getTool(job.getToolId());
            } catch (IOException e1) {
                logger.error("cannot schedule new job " + jobIdPair + ": failed to get the tool from toolbox", e1);
                return;
            }

            if (tool == null) {
                // session import creates new jobs with bogus tooldIds like
                // "operation-definition-id-import"
                // maybe we shouldn't log this at all if the job is already in final state?
                logger.error("cannot schedule new job " + jobIdPair + ": tool not found: " + job.getToolId(), e);
                return;
            }

            try {
                runtime = this.toolbox.getRuntime(tool.getRuntime());

            } catch (RestException e1) {
                logger.error("cannot schedule new job " + jobIdPair + ": failed to get the runtime from toolbox", e);
                return;
            }

            if (runtime == null) {
                logger.error("cannot schedule new job " + jobIdPair + ", runtime not found: " + tool.getRuntime());
                return;
            }
        }

        synchronized (jobs) {
            switch (e.getType()) {
            case CREATE:
                switch (job.getState()) {
                case NEW:

                    if (jobs.get(jobIdPair) != null) {
                        // created between the subscription and the query of getStateFromDb(),
                        // which scheduled it already: scheduling it again would start a second
                        // pod and fail on the job's state in the session-db
                        logger.info("received a new job " + jobIdPair + ", but it's known already");
                        break;
                    }

                    // when a client adds a new job, try to schedule it immediately
                    logger.info("received a new job " + jobIdPair + ", trying to schedule it");
                    SchedulerJob jobState = jobs.addNewJob(jobIdPair, job.getCreatedBy(), getSlots(job, tool),
                            getStorage(job, tool),
                            tool, runtime);
                    schedule(jobIdPair, jobState);

                    break;
                default:
                    break;
                }
                break;

            case UPDATE:

                // when the comp has finished the job, we can forget it
                if (job.getState().isFinishedByComp()) {
                    logger.info("job " + jobIdPair + " finished by comp");

                    if (jobs.get(jobIdPair) != null) {
                        this.bashJobScheduler.removeFinishedJob(jobIdPair);
                        removeJob(jobIdPair);
                    } else {
                        logger.error("job not found");
                    }
                }

                // job has been cancelled, remove it from the scheduler
                else if (job.getState() == JobState.CANCELLED) {
                    cancelJob(jobIdPair);

                } else if (job.getState() == JobState.EXPIRED_WAITING) {
                    logger.info("received event, job " + jobIdPair + " was set to " + JobState.EXPIRED_WAITING);

                } else {

                    SchedulerJob schedulerJob = jobs.get(jobIdPair);

                    if (schedulerJob == null) {

                        logger.warn("job " + jobIdPair
                                + " was updated, but scheduler doesn't know about it (is there multiple schedulers?");
                    }
                }
                break;
            case DELETE:
                cancelJob(jobIdPair);
                break;
            default:
                break;
            }
        }
    }

    private void cancelJob(IdPair jobIdPair) {

        synchronized (jobs) {

            logger.info("cancel job " + jobIdPair);

            if (jobs.get(jobIdPair) != null) {
                // frees the slots right away, although the pod is deleted in the background:
                // a waiting job can get its pod while the cancelled one is still terminating
                this.bashJobScheduler.cancelJob(jobIdPair);
                removeJob(jobIdPair);
            }
        }
    }

    /**
     * Timer for checking the timeouts, and for giving the waiting jobs a turn
     */
    private void handleJobTimer() {

        synchronized (jobs) {

            // check max queuing time

            for (IdPair jobIdPair : jobs.getNewJobs().keySet()) {
                SchedulerJob jobState = jobs.get(jobIdPair);

                if (jobState.getTimeSinceNew() > waitRunnableTimeout) {

                    // server full
                    expire(jobIdPair,
                            "There was no computing resources available to run this job, please try again later", null);
                }
            }

            // check if scheduled job is actually running already

            for (IdPair jobIdPair : jobs.getScheduledJobs().keySet()) {
                Instant lastHeartbeat = this.bashJobScheduler.getLastHeartbeat(jobIdPair);

                if (lastHeartbeat == null) {

                    // not running yet

                    if (jobs.get(jobIdPair).getTimeSinceScheduled() > this.waitTimeout
                            * SCHEDULED_TIMEOUT_FACTOR) {
                        // JobSchedule should have call busy() already
                        logger.warn("JobScheduler has kept " + jobIdPair + " in scheduled state too long, timeout");
                        this.busy(jobIdPair);
                    }

                } else {

                    // running in scheduler, comp will change the state in db and client later
                    logger.info("scheduled job " + jobIdPair + " has heartbeat, set a running timestamp");
                    jobs.get(jobIdPair).setRunningTimestamp();
                }
            }

            // if the the running job hasn't sent heartbeats for some time, something
            // unexpected has happened for the
            // comp and the job is lost

            for (IdPair jobIdPair : jobs.getRunningJobs().keySet()) {
                Instant lastHeartbeat = this.bashJobScheduler.getLastHeartbeat(jobIdPair);

                // the job never really started. Probably comp startup failed because of missing
                // runtime or something.
                boolean noHeartbeat = (lastHeartbeat == null);

                // not really finished, but lost, but let's try to clean up anyway
                // the comp pod may have had heartbeat for a moment even when the startup fails
                boolean heartbeatLost = lastHeartbeat != null
                        && lastHeartbeat.until(Instant.now(), ChronoUnit.SECONDS) > heartbeatLostTimeout;

                if (noHeartbeat || heartbeatLost) {

                    String expirationMessage = "heartbeat lost";
                    ;

                    if (noHeartbeat) {
                        expirationMessage = "no heartbeat";
                    }

                    // let's try collect the comp logs to show to reason
                    String compLog = null;

                    try {
                        compLog = this.bashJobScheduler.getLog(jobIdPair);
                        this.bashJobScheduler.logCompLog(jobIdPair, compLog);

                    } catch (Exception e) {
                        logger.error("failed to get comp logs", e);
                        compLog = "failed to get comp logs";
                    }

                    // try to clean-up in any case
                    this.bashJobScheduler.removeFinishedJob(jobIdPair);
                    expire(jobIdPair, expirationMessage, compLog);
                }
            }

            // give the waiting jobs a turn if one of them could run now. Usually
            // removeJob() has done it already when the slots were freed, but a pass that
            // stopped on a session-db failure leaves jobs in the queue with free slots
            if (isQueueRunnable()) {
                logger.info("a waiting job could run now");
                rescheduleNewJobs();
            }
        }

        // logger.info(RestUtils.asJson(this.getStatus(), false));
    }

    private void schedule(IdPair idPair, SchedulerJob jobState) {

        boolean perUserSlotsReached = false;
        boolean perUserStorageReached = false;

        synchronized (jobs) {

            int userNewCount = jobs.getNewSlots(jobState.getUserId());

            // check if user is allowed to run jobs of this size
            if (jobState.getSlots() > this.maxScheduledAndRunningSlotsPerUser) {
                logger.info("user " + jobState.getUserId() + " doesn't have enough slots for the tool");
                this.jobs.remove(idPair);
                this.endJob(idPair, JobState.ERROR,
                        "Not enough job slots. The tool requires " + jobState.getSlots()
                                + " slots but your user account can have only "
                                + this.maxScheduledAndRunningSlotsPerUser + " slots running.",
                        null);
                return;
            }

            // fail the job immediately if user has created thousands of new jobs
            if (userNewCount + jobState.getSlots() > this.maxNewSlotsPerUser) {
                logger.info("max job count of new jobs (" + this.maxNewSlotsPerUser + ") reached by user "
                        + jobState.getUserId());

                this.jobs.remove(idPair);
                this.endJob(idPair, JobState.ERROR,
                        "Maximum number of new jobs per user (" + this.maxNewSlotsPerUser + ") reached.", null);
                return;
            }

            // keep in queue if normal personal limit of running jobs is reached
            if (!hasUserSlots(jobState)) {
                logger.info("max job count of running jobs (" + this.maxScheduledAndRunningSlotsPerUser
                        + ") reached by user " + jobState.getUserId());
                // user's slot quota is full
                // keep the job in queue and try again later
                perUserSlotsReached = true;
            }

            // counting only special requests for now
            int jobStorage = getStorage(jobState);

            // check if user is allowed to run jobs of this size
            if (jobStorage > this.maxScheduledAndRunningStoragePerUser) {
                logger.info("user " + jobState.getUserId() + " cannot run jobs with storage " + jobStorage);
                this.jobs.remove(idPair);
                this.endJob(idPair, JobState.ERROR,
                        "Not enough job storage. The job requested " + jobStorage
                                + " GiB but your user account can use only "
                                + this.maxScheduledAndRunningStoragePerUser + " GiB.",
                        null);
                return;
            }

            // keep in queue if normal personal limit of storage in running jobs is reached
            if (!hasUserStorage(jobState)) {
                logger.info("max job storage of running jobs (" + this.maxScheduledAndRunningStoragePerUser
                        + ") reached by user " + jobState.getUserId());
                // user's slot quota is full
                // keep the job in queue and try again later
                perUserStorageReached = true;
            }

            // schedule

            // set the schedule timestamp to be able to calculate user's slot quota when
            // many jobs are started at the same time
            if (!perUserSlotsReached && !perUserStorageReached) {
                jobState.setScheduleTimestamp();
            }
        }

        if (perUserSlotsReached || perUserStorageReached) {

            // the session-db update is made here, under the caller's jobs lock like
            // the rest of the scheduler's session-db calls
            HashSet<JobState> allowedStates = new HashSet<>() {
                {
                    add(JobState.NEW);
                    add(JobState.WAITING);
                }
            };

            try {
                String stateDetail = "max job count reached";

                if (perUserStorageReached) {
                    stateDetail = "max storage reached";
                }

                this.bashJobScheduler.updateDbJob(idPair, JobState.WAITING, stateDetail, null, allowedStates);

            } catch (IllegalStateException e) {
                logger.error("failed to update job " + idPair.toString(), e);
                return;
            } catch (RestException e) {
                // the job stays in the queue
                logger.error("failed to update job " + idPair.toString(), e);
                sessionDbFailed = true;
                return;
            }

        } else {

            logger.info("schedule job " + idPair);

            try {
                this.bashJobScheduler.scheduleJob(idPair, jobState.getSlots(), jobState.getStorage(),
                        jobState.getTool(), jobState.getRuntime());

            } catch (RestException e) {
                // the job scheduler released the slots. Keep the job in the queue: it's
                // tried again when the next job leaves the scheduler or from the job
                // timer, and the pass that may be running stops here
                logger.error("failed to schedule job " + idPair + ", keep it in the queue", e);
                synchronized (jobs) {
                    jobState.removeScheduled();
                    sessionDbFailed = true;
                }
            }
        }
    }

    /**
     * Whether the user's scheduled and running jobs leave slots for this one
     *
     * The caller holds the jobs lock.
     */
    private boolean hasUserSlots(SchedulerJob jobState) {
        int userScheduledCount = jobs.getScheduledSlots(jobState.getUserId());
        int userRunningCount = jobs.getRunningSlots(jobState.getUserId());

        return userRunningCount + userScheduledCount + jobState.getSlots() <= this.maxScheduledAndRunningSlotsPerUser;
    }

    /**
     * Whether the user's scheduled and running jobs leave storage for this one
     *
     * The caller holds the jobs lock.
     */
    private boolean hasUserStorage(SchedulerJob jobState) {
        int userScheduledStorage = jobs.getScheduledStorage(jobState.getUserId());
        int userRunningStorage = jobs.getRunningStorage(jobState.getUserId());

        return userRunningStorage + userScheduledStorage
                + getStorage(jobState) <= this.maxScheduledAndRunningStoragePerUser;
    }

    /**
     * The job's storage request, counting only special requests for now
     */
    private static int getStorage(SchedulerJob jobState) {
        return jobState.getStorage() != null ? jobState.getStorage() : 0;
    }

    /**
     * Whether some waiting job could run now: the job scheduler has the slots for
     * it and its user's limits allow it
     *
     * Checked by the job timer before it starts a pass, so that the timer doesn't
     * run a pass every second over a queue that can't move: each attempt in a
     * pass updates the job's WAITING state in the session-db. A pass started for
     * a runnable job schedules it, which changes the answer. The caller holds the
     * jobs lock.
     */
    private boolean isQueueRunnable() {

        if (jobs.getNewJobs().isEmpty()) {
            return false;
        }

        int freeSlots = this.bashJobScheduler.getFreeSlots();

        for (SchedulerJob jobState : jobs.getNewJobs().values()) {
            if (jobState.getSlots() <= freeSlots && hasUserSlots(jobState) && hasUserStorage(jobState)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Move from NEW to EXPIRED_WAITING
     * 
     * @param jobId
     * @param reason
     * @param screenOutput
     */
    public void expire(IdPair jobId, String reason, String screenOutput) {
        logger.warn("expire job " + jobId + ": " + reason);
        synchronized (jobs) {
            removeJob(jobId);
        }
        endJob(jobId, JobState.EXPIRED_WAITING, reason, screenOutput);
    }

    /**
     * Set dbState in the session-db
     * 
     * This should be used only when anything else isn't updating the job, e.g. NEW
     * or EXPIRED_WAITING jobs. Job's end time is set to current time.
     * 
     * @param jobId
     * @param reason
     */
    private void endJob(IdPair jobId, JobState jobState, String reason, String podLog) {
        try {
            Job job = sessionDbClient.getJob(jobId.getSessionId(), jobId.getJobId());
            job.setEndTime(Instant.now());
            job.setState(jobState);
            job.setStateDetail("Job state " + jobState + " (" + reason + ")");

            if (podLog != null) {
                if (job.getScreenOutput() != null && job.getScreenOutput().isEmpty()) {
                    // keep both screenoutput and pod log, for example in case the pod is OOMKilled
                    job.setScreenOutput(job.getScreenOutput() + "\n\n" + podLog);
                }
                job.setScreenOutput(podLog);
            }
            sessionDbClient.updateJob(jobId.getSessionId(), job);
        } catch (RestException e) {
            logger.error("could not set an old job " + jobId + " to " + jobState, e);
        }
    }

    /**
     * First 4 letters of the UUID for log messages
     * 
     * @param id
     * @return
     */
    public static String asShort(UUID id) {
        return id.toString().substring(0, 4);
    }

    public Map<String, Object> getStatus() {
        HashMap<String, Object> status = new HashMap<>();

        synchronized (jobs) {
            status.put("newJobCount", jobs.getNewJobs().size());
            status.put("runningJobCount", jobs.getRunningJobs().size());
            status.put("scheduledJobCount", jobs.getScheduledJobs().size());

            status.put("newSlotCount", SchedulerJobs.getSlots(jobs.getNewJobs().values()));
            status.put("runningSlotCount", SchedulerJobs.getSlots(jobs.getRunningJobs().values()));
            status.put("scheduledSlotCount", SchedulerJobs.getSlots(jobs.getScheduledJobs().values()));
        }

        status.putAll(this.bashJobScheduler.getStatus());

        return status;
    }

    /**
     * Forget a job
     *
     * If the job held slots, i.e. it was scheduled or running, the waiting jobs
     * get a turn. Release the job in the job scheduler before this. The caller
     * holds the jobs lock.
     */
    private SchedulerJob removeJob(IdPair idPair) {

        SchedulerJob removedJob = jobs.remove(idPair);

        if (removedJob != null && !removedJob.isNew()) {
            rescheduleNewJobs();
        }

        return removedJob;
    }

    /**
     * Try to schedule all waiting jobs, oldest first
     *
     * Called by removeJob(), and by the job timer when a waiting job could run
     * (isQueueRunnable()). The caller holds the jobs lock. When the session-db
     * fails, schedule() keeps the job in the queue and sets sessionDbFailed, and
     * the pass stops: the remaining jobs would fail the same way. They are all
     * tried again on a later pass. The rescheduling flag guards against a path
     * that removes a job during the pass, e.g. expire() of a job whose tool is
     * gone: that call returns right away, because the running pass tries the
     * remaining jobs anyway. An attempt that throws doesn't stop the others, nor
     * the caller: expire() must still get to endJob().
     */
    private void rescheduleNewJobs() {

        if (rescheduling) {
            return;
        }

        List<Entry<IdPair, SchedulerJob>> newJobs = jobs.getNewJobs().entrySet().stream()
                .sorted(Entry.comparingByValue(Comparator.comparing(SchedulerJob::getNewTimestamp)))
                .collect(Collectors.toList());

        if (newJobs.size() > 0) {
            logger.info("rescheduling " + newJobs.size() + " waiting jobs");
            rescheduling = true;
            sessionDbFailed = false;
            try {
                int tried = 0;
                for (Entry<IdPair, SchedulerJob> job : newJobs) {
                    try {
                        schedule(job.getKey(), job.getValue());
                    } catch (RuntimeException e) {
                        logger.error("failed to reschedule job " + job.getKey(), e);
                    }
                    tried++;
                    if (sessionDbFailed) {
                        logger.warn("session-db failed, " + (newJobs.size() - tried)
                                + " waiting jobs are left in the queue");
                        break;
                    }
                }
            } finally {
                rescheduling = false;
            }
        }
    }

    @Override
    public void busy(IdPair idPair) {
        synchronized (jobs) {
            jobs.get(idPair).removeScheduled();
        }
    }
}
