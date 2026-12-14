package fi.csc.chipster.scheduler;

public interface JobSchedulerCallback {

    /**
     * The job can't be run: set it to EXPIRED_WAITING in the session-db and forget
     * it
     */
    void expire(IdPair jobIdPair, String string, String screenOutput);

    /**
     * The job is in a final state in the session-db already, e.g. cancelled:
     * forget it without touching the session-db
     */
    void forget(IdPair idPair);

    /** The job scheduler is full, keep the job in the queue */
    void busy(IdPair idPair);
}
