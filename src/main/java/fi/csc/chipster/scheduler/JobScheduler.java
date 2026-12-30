package fi.csc.chipster.scheduler;

import java.time.Instant;

import fi.csc.chipster.sessiondb.RestException;
import fi.csc.chipster.toolbox.ToolboxTool;
import fi.csc.chipster.toolbox.runtime.Runtime;

public interface JobScheduler {

    /**
     * Run the job, or call busy() if it has to wait
     *
     * @throws RestException the session-db failed. The job holds nothing in the
     *                       job scheduler and can be tried again.
     */
    public void scheduleJob(IdPair idPair, int slots, Integer storage, ToolboxTool toolboxTool, Runtime toolboxRuntime)
            throws RestException;

    public void cancelJob(IdPair idPair);

    public void removeFinishedJob(IdPair idPair);

    public Instant getLastHeartbeat(IdPair idPair);

    public long getHeartbeatInterval();

    /**
     * Slots not held by the scheduled and running jobs, i.e. room for a waiting
     * job of at most this many slots
     */
    public int getFreeSlots();

    public void addRunningJob(IdPair idPair, int slots, Integer storage, ToolboxTool tool, Runtime runtime);

    public String getLog(IdPair jobIdPair);

    public void logCompLog(IdPair jobIdPair, String compLog);
}
