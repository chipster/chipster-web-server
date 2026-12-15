package fi.csc.chipster.scheduler;

public interface JobSchedulerCallback {

    void expire(IdPair jobIdPair, String string, String screenOutput);

    void busy(IdPair idPair);
}
