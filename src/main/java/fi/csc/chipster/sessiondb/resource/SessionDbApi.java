package fi.csc.chipster.sessiondb.resource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.SessionEventListener;
import org.hibernate.StaleStateException;
import org.hibernate.exception.ConstraintViolationException;
import org.hibernate.query.MutationQuery;

import fi.csc.chipster.rest.RestUtils;
import fi.csc.chipster.rest.exception.ConflictException;
import fi.csc.chipster.rest.hibernate.HibernateUtil;
import fi.csc.chipster.rest.hibernate.HibernateUtil.HibernateRunnable;
import fi.csc.chipster.rest.websocket.PubSubServer;
import fi.csc.chipster.sessiondb.FileUtils;
import fi.csc.chipster.sessiondb.SessionDbTopicConfig;
import fi.csc.chipster.sessiondb.model.Dataset;
import fi.csc.chipster.sessiondb.model.DatasetIdPair;
import fi.csc.chipster.sessiondb.model.File;
import fi.csc.chipster.sessiondb.model.FileState;
import fi.csc.chipster.sessiondb.model.Input;
import fi.csc.chipster.sessiondb.model.Job;
import fi.csc.chipster.sessiondb.model.JobIdPair;
import fi.csc.chipster.sessiondb.model.Label;
import fi.csc.chipster.sessiondb.model.LabelIdPair;
import fi.csc.chipster.sessiondb.model.MetadataFile;
import fi.csc.chipster.sessiondb.model.Output;
import fi.csc.chipster.sessiondb.model.Parameter;
import fi.csc.chipster.sessiondb.model.Rule;
import fi.csc.chipster.sessiondb.model.Session;
import fi.csc.chipster.sessiondb.model.SessionEvent;
import fi.csc.chipster.sessiondb.model.SessionEvent.EventType;
import fi.csc.chipster.sessiondb.model.SessionEvent.ResourceType;
import fi.csc.chipster.sessiondb.model.SessionState;
import jakarta.persistence.OptimisticLockException;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Root;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.core.SecurityContext;

public class SessionDbApi {
    private static Logger logger = LogManager.getLogger();

    private HibernateUtil hibernate;
    private RuleTable ruleTable;
    private PubSubServer events;

    public SessionDbApi(HibernateUtil hibernate, RuleTable ruleTable) {
        this.hibernate = hibernate;
        this.ruleTable = ruleTable;

    }

    public List<Rule> deleteRulesWithUser(String username) {
        // 1) own rule only -> delete rule
        // 2) own rule and shared ro -> delete all rules (own and ro)
        // 3) own rule, shared rw by me, delete own and shared by me
        // 4) shared ro to me, delete shared to me
        // 5) shared rw to me, delete shared to me
        //
        // As a summary, delete all rules where username or sharedBy is me
        // (and delete session if no rules left)

        List<Rule> rulesToDelete = new ArrayList<Rule>();

        // get sessions I have shared to someone
        List<Rule> sharedByMeRules = ruleTable.getShares(username);
        rulesToDelete.addAll(sharedByMeRules);

        // get sessions I have access to, except those shared to 'everyone'
        List<Rule> ownRules = ruleTable.getRulesOwn(username);
        rulesToDelete.addAll(ownRules);

        for (Rule rule : rulesToDelete) {
            deleteRule(rule.getSession(), rule, hibernate.session(), true);
        }

        return rulesToDelete;
    }

    public void deleteRule(Session session, Rule rule, org.hibernate.Session hibernateSession,
            boolean deleteSessionIfLastRule) {

        ruleTable.delete(session.getSessionId(), rule, hibernate.session());

        // why session.getRules() complains: failed to lazily initialize a collection,
        // could not initialize proxy - no Session?
        List<Rule> sessionRules = ruleTable.getRules(session.getSessionId());

        publishRuleEvent(session.getSessionId(), sessionRules, rule, EventType.DELETE);

        if (deleteSessionIfLastRule) {
            deleteSessionIfOrphan(session);
        }

    }

    public void publishRuleEvent(UUID sessionId, Collection<Rule> sessionRules, Rule rule, EventType eventType) {

        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                new SessionEvent(sessionId, ResourceType.RULE, rule.getRuleId(), eventType),
                hibernate.session());

        Set<String> usernames = sessionRules.stream()
                .filter(r -> r.getUsername() != null)
                // don't inform about the example sessions
                .filter(r -> !RuleTable.EVERYONE.equals(r.getUsername())).map(r -> r.getUsername())
                .collect(Collectors.toSet());

        // it seems to be possible to create a Rule with null username by leaving the
        // recipient empty
        if (rule.getUsername() != null) {
            // when session is being shared, the recipient is not in the session yet
            usernames.add(rule.getUsername());
        }

        // send events to username topics to update the session list
        for (String username : usernames) {
            publish(SessionDbTopicConfig.USERS_TOPIC_PREFIX + username,
                    new SessionEvent(sessionId, ResourceType.RULE, rule.getRuleId(), eventType),
                    hibernate.session());
        }
    }

    public void publish(final String topic, final SessionEvent obj, org.hibernate.Session hibernateSession) {
        // publish the event only after the transaction is completed to make
        // sure that the modifications are visible
        hibernateSession.addEventListeners(new SessionEventListener() {
            @Override
            public void transactionCompletion(boolean successful) {
                // nothing changed if the transaction was rolled back. Especially file-storage
                // must not delete the files of datasets that still exist
                if (!successful) {
                    return;
                }
                // publish the original event
                events.publish(topic, obj);

                // global topics for servers
                if (ResourceType.JOB == obj.getResourceType()) {
                    events.publish(SessionDbTopicConfig.ALL_JOBS_TOPIC, obj);
                }
                // global AUTHORIZATIONS_TOPIC and SESSIONS_TOPIC and DATASETS_TOPIC hasn't been
                // needed yet
            }
        });
    }

    public void publishAllTopics(SessionEvent event, org.hibernate.Session hibernateSession, Set<String> topicsToSkip) {
        // publish the event only after the transaction is completed to make
        // sure that the modifications are visible
        hibernateSession.addEventListeners(new SessionEventListener() {
            @Override
            public void transactionCompletion(boolean successful) {
                if (!successful) {
                    return;
                }
                events.publishAllTopics(event, topicsToSkip);
            }
        });
    }

    public void deleteSessionIfOrphan(Session session) {

        // don't count public read-only rules, because those can't be deleted afterwards
        long count = ruleTable.getRules(session.getSessionId()).stream()
                .filter(r -> r.isReadWrite() && !RuleTable.EVERYONE.equals(r.getUsername())).count();

        if (count == 0) {
            logger.debug("last rule deleted, delete the session too");
            // false if it was deleted in between, which is what we wanted anyway
            deleteSession(session);
        } else {
            logger.debug(count + " rules left, session kept");
        }
    }

    /**
     * Delete a session
     * 
     * @param session
     * @return false if the session was already deleted in between, e.g. by another
     *         request of the same client, and nothing was done
     */
    public boolean deleteSession(Session session) {

        UUID sessionId = session.getSessionId();
        // before setSessionState() below changes it in the object
        SessionState loadedState = session.getState();

        /*
         * Run in separate transaction so that others will see the state change
         * immediately. The method sessionFactory.getCurrentSession() will still return
         * the original session, so be careful to use the innerSession only.
         */
        Boolean found = HibernateUtil.runInTransaction(new HibernateRunnable<Boolean>() {
            @Override
            public Boolean run(org.hibernate.Session innerSession) {
                return setSessionState(session, SessionState.DELETE, null, innerSession);
            }
        }, hibernate.getSessionFactory(), false);

        if (found == null) {
            // runInTransaction() logged the exception
            throw new InternalServerErrorException("setting the state of the session " + sessionId + " failed");
        }

        if (!found) {
            logger.info("session " + sessionId + " was deleted already");
            return false;
        }

        /*
         * A session in the DELETE state is left from an earlier deletion that failed. Its state
         * before that isn't known, so make it READY rather than leave it read-only for good.
         * READY keeps it from being cleaned up like an unsaved temporary session.
         *
         * The state is from the start of this request, so a failed deletion can undo a save that
         * committed in between, see the known limitations in PR #77.
         */
        SessionState previousState = SessionState.DELETE == loadedState ? SessionState.READY : loadedState;

        /*
         * If this transaction fails, the session and its contents stay, so put the previous state
         * back. Otherwise the session would stay read-only. This covers also the deletions of
         * several sessions in one transaction, e.g. when an admin deletes a user.
         */
        hibernate.session().addEventListeners(new SessionEventListener() {
            @Override
            public void transactionCompletion(boolean successful) {
                if (successful) {
                    return;
                }
                logger.info("deletion of session " + sessionId + " failed, set its state back to " + previousState);
                // only if it's still in the DELETE state and wasn't deleted by another request
                HibernateUtil.runInTransaction(
                        innerSession -> setSessionState(session, previousState, SessionState.DELETE, innerSession),
                        hibernate.getSessionFactory(), false);
            }
        });

        /*
         * All datasets have to be removed first, because the dataset owns the reference
         * between the dataset and the session.
         */
        if (!deleteDatasetsAndJobs(session)) {
            logger.info("session " + sessionId + " was deleted by another request");
            return false;
        }

        try {
            // see the note about datasets above
            for (Rule rule : ruleTable.getRules(sessionId)) {
                // argument "deleteSessionIfLastRule" is set to false, because it would call
                // this method again
                deleteRule(session, rule, hibernate.session(), false);
            }

            // Labels have no JPA relationship or database cascade to the session, so
            // they must be deleted explicitly or they would be orphaned. The datasets
            // that referenced these labels are already deleted above, so there is no
            // need to scrub labelIds from datasets the way deleteLabel() does.
            for (Label label : getLabels(hibernate.session(), sessionId)) {
                HibernateUtil.delete(label, label.getLabelIdPair(), hibernate.session());
                publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                        new SessionEvent(sessionId, ResourceType.LABEL, label.getLabelId(), EventType.DELETE),
                        hibernate.session());
            }
        } catch (PersistenceException e) {
            // a user deleted their own rule or a label at the same time (that doesn't check the
            // session state), so it was already gone
            if (!isCausedBy(e, OptimisticLockException.class, StaleStateException.class)) {
                throw e;
            }
            // or another deletion of the same session deleted them
            logger.warn("session " + sessionId + " was modified or deleted during the deletion");
            throw new ConflictException("the session was modified or deleted during the deletion, try again");
        }

        /*
         * Writes to the session are refused after the state change above, but a write that
         * checked the state just before it may still commit during the deletion. Its rows would
         * be left behind without a session (or a new rule would fail the deletion of the session
         * on its foreign key), so fail and let the client try again.
         */
        String countQuery = "select count(*) from %s x where x.%s = :sessionId";
        for (String[] entity : new String[][] { { "Dataset", "datasetIdPair.sessionId" },
                { "Job", "jobIdPair.sessionId" }, { "Label", "labelIdPair.sessionId" },
                { "Rule", "session.sessionId" } }) {
            long left = hibernate.session()
                    .createQuery(String.format(countQuery, entity[0], entity[1]), Long.class)
                    .setParameter("sessionId", sessionId).getSingleResult();
            if (left > 0) {
                throw sessionModifiedDuringDeletion(sessionId);
            }
        }

        /*
         * A session update that checked the state just before the state change can still
         * overwrite it with its old state, which would let writes through again. Query the
         * state, because the Hibernate session would return its own copy.
         */
        SessionState state = getStateInDb(sessionId);
        if (state == null) {
            logger.info("session " + sessionId + " was deleted by another request");
            return false;
        }
        if (SessionState.DELETE != state) {
            throw sessionModifiedDuringDeletion(sessionId);
        }

        try {
            // a statement instead of HibernateUtil.delete(), which would fail if another request
            // deleted the session after the query above
            int deleted = hibernate.session()
                    .createMutationQuery("delete from Session s where s.sessionId = :sessionId")
                    .setParameter("sessionId", sessionId)
                    .executeUpdate();
            hibernate.session().detach(session);
            if (deleted == 0) {
                logger.info("session " + sessionId + " was deleted by another request");
                return false;
            }
        } catch (PersistenceException e) {
            // a rule created after the check above
            if (!isCausedBy(e, ConstraintViolationException.class)) {
                throw e;
            }
            throw sessionModifiedDuringDeletion(sessionId);
        }

        SessionEvent event = new SessionEvent(sessionId, ResourceType.SESSION, null, EventType.DELETE,
                session.getState());
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(), event, hibernate.session());

        return true;
    }

    /**
     * Delete all datasets and jobs of the session, and the files that no other dataset uses
     *
     * Each table is deleted with one statement, whatever the size of the session. Deleting the
     * rows one by one with deleteDataset() and deleteJob() took two statements for each row,
     * because Hibernate updated each row before deleting it (it doesn't see the JSON columns as
     * unchanged), and a query for each dataset's file.
     *
     * The events are the same as from deleteDataset(), deleteJob() and deleteFile().
     *
     * @param session
     * @return false if another request deleted the session in between, and nothing was done
     */
    private boolean deleteDatasetsAndJobs(Session session) {

        UUID sessionId = session.getSessionId();
        org.hibernate.Session hibernateSession = hibernate.session();

        List<Dataset> datasets = SessionDbApi.getDatasets(hibernateSession, session);
        List<Job> jobs = getJobs(hibernateSession, session);

        // files of this session's datasets that no dataset of other sessions uses
        List<File> files = hibernateSession.createQuery(
                "select distinct d.file from Dataset d where d.datasetIdPair.sessionId = :sessionId "
                        + "and not exists (from Dataset other where other.file = d.file "
                        + "and other.datasetIdPair.sessionId <> :sessionId)",
                File.class)
                .setParameter("sessionId", sessionId)
                .list();

        int deletedDatasets = hibernateSession
                .createMutationQuery("delete from Dataset d where d.datasetIdPair.sessionId = :sessionId")
                .setParameter("sessionId", sessionId)
                .executeUpdate();

        int deletedJobs = hibernateSession
                .createMutationQuery("delete from Job j where j.jobIdPair.sessionId = :sessionId")
                .setParameter("sessionId", sessionId)
                .executeUpdate();

        // a dataset or job committed after the listing above would be deleted without its events
        // and its file
        if (deletedDatasets != datasets.size() || deletedJobs != jobs.size()) {
            // or another deletion of the same session deleted them, while this one waited for its
            // locks
            if (getStateInDb(sessionId) == null) {
                return false;
            }
            throw sessionModifiedDuringDeletion(sessionId);
        }

        // the JDBC driver allows at most 32767 parameters in one statement
        List<UUID> fileIds = files.stream().map(File::getFileId).collect(Collectors.toList());
        try {
            for (int i = 0; i < fileIds.size(); i += 1000) {
                hibernateSession.createMutationQuery("delete from File f where f.fileId in (:fileIds)")
                        .setParameterList("fileIds", fileIds.subList(i, Math.min(i + 1000, fileIds.size())))
                        .executeUpdate();
            }
        } catch (PersistenceException e) {
            if (!isCausedBy(e, ConstraintViolationException.class)) {
                throw e;
            }
            // a dataset of another session started to use the file after the query above, e.g. when
            // the dataset was copied there. The next try sees it and keeps the file.
            throw sessionModifiedDuringDeletion(sessionId);
        }

        // the bulk deletes bypass the Hibernate session, so don't let it keep the deleted objects
        datasets.forEach(hibernateSession::detach);
        jobs.forEach(hibernateSession::detach);
        files.forEach(hibernateSession::detach);

        for (File file : files) {
            // delete from storage
            publish(SessionDbTopicConfig.ALL_FILES_TOPIC,
                    new SessionEvent(null, ResourceType.FILE, file.getFileId(), EventType.DELETE, null,
                            RestUtils.asJson(file), null),
                    hibernateSession);
        }

        for (Dataset dataset : datasets) {
            publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                    new SessionEvent(sessionId, ResourceType.DATASET, dataset.getDatasetId(), EventType.DELETE),
                    hibernateSession);
        }

        for (Job job : jobs) {
            publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                    new SessionEvent(sessionId, ResourceType.JOB, job.getJobId(), EventType.DELETE, job.getState()),
                    hibernateSession);
        }

        return true;
    }

    /**
     * The state of the session in the db, not the copy in the Hibernate session
     *
     * @param sessionId
     * @return null if the session doesn't exist
     */
    private SessionState getStateInDb(UUID sessionId) {
        return hibernate.session()
                .createQuery("select s.state from Session s where s.sessionId = :sessionId", SessionState.class)
                .setParameter("sessionId", sessionId).uniqueResult();
    }

    @SafeVarargs
    static boolean isCausedBy(Throwable e, Class<? extends Throwable>... types) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            for (Class<? extends Throwable> type : types) {
                if (type.isInstance(t)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static ConflictException sessionModifiedDuringDeletion(UUID sessionId) {
        logger.warn("session " + sessionId + " was modified during the deletion");
        return new ConflictException("the session was modified during the deletion, try again");
    }

    /**
     * Update only the state of a session
     * 
     * The Session object was loaded at the start of the request, so writing it
     * back whole like updateSession() does would undo a PUT that committed in
     * between, see updateSessionAccessed(). For the same reason the state in the
     * object may be stale, and expectedState lets the caller check the state in
     * the db instead.
     * 
     * An exception to updating the whole session, see updateSession() before
     * copying this to other columns.
     * 
     * @param session
     * @param state
     * @param expectedState    update only if the session has this state in the db,
     *                         null to update in any state
     * @param hibernateSession
     * @return false if nothing was updated: the session wasn't in the expected
     *         state, or it was deleted in between
     */
    public boolean setSessionState(Session session, SessionState state, SessionState expectedState,
            org.hibernate.Session hibernateSession) {
        UUID sessionId = session.getSessionId();

        String hql = "update Session set state = :state where sessionId = :sessionId";
        if (expectedState != null) {
            hql += " and state = :expectedState";
        }

        MutationQuery query = hibernateSession.createMutationQuery(hql)
                .setParameter("state", state)
                .setParameter("sessionId", sessionId);
        if (expectedState != null) {
            query.setParameter("expectedState", expectedState);
        }

        if (query.executeUpdate() == 0) {
            return false;
        }

        session.setState(state);

        SessionEvent event = new SessionEvent(sessionId, ResourceType.SESSION, sessionId, EventType.UPDATE, state);
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(), event, hibernateSession);

        return true;
    }

    /**
     * Write the whole session
     * 
     * This is the normal way to update a session: the object comes whole from one
     * request, so its columns stay consistent with each other. The cost is that a
     * stale object, loaded before another request committed, undoes that request's
     * change.
     * 
     * setSessionState() and updateSessionAccessed() are exceptions that update
     * only one column, because their callers write a Session that was loaded at
     * the start of the request, and a lost update there was a real problem. Don't
     * add more of these without considering what they can combine to: two requests
     * that each update different columns can leave a combination that neither of
     * them meant, e.g. a state that doesn't fit the values of the other columns,
     * and a whole-object write of an object loaded before an update of one column
     * puts the old value back. If this is needed more widely, optimistic locking
     * (@Version, like in auth's User) would detect the conflicts instead.
     * 
     * @param session
     * @param hibernateSession
     */
    public void updateSession(Session session, org.hibernate.Session hibernateSession) {
        UUID sessionId = session.getSessionId();
        session.setNotes(removeNulCharacters(session.getNotes(), "notes of session " + sessionId));
        // persist
        HibernateUtil.update(session, session.getSessionId(), hibernateSession);

        SessionEvent event = new SessionEvent(sessionId, ResourceType.SESSION, sessionId, EventType.UPDATE,
                session.getState());
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(), event, hibernateSession);
    }

    /**
     * Update only the accessed time of a session
     * 
     * SessionResource.get() updates it on every open of a session. Writing the
     * whole Session back like updateSession() does would undo a concurrent PUT,
     * e.g. the new name or the READY state of a renamed temporary session, with
     * the stale copy of this GET. setSessionState() has the same problem and the
     * same fix.
     * 
     * An exception to updating the whole session, see updateSession() before
     * copying this to other columns.
     * 
     * @param sessionId
     * @param accessed
     * @param hibernateSession
     */
    public void updateSessionAccessed(UUID sessionId, Instant accessed, org.hibernate.Session hibernateSession) {
        hibernateSession
                .createMutationQuery("update Session set accessed = :accessed where sessionId = :sessionId")
                .setParameter("accessed", accessed)
                .setParameter("sessionId", sessionId)
                .executeUpdate();
    }

    public List<Rule> getRules(UUID sessionId) {
        return ruleTable.getRules(sessionId);
    }

    public void setPubSubServer(PubSubServer pubSubServer) {
        this.events = pubSubServer;
    }

    public void deleteDataset(Dataset dataset, UUID sessionId) {

        HibernateUtil.delete(dataset, dataset.getDatasetIdPair(), hibernate.session());

        if (dataset.getFile() != null && dataset.getFile().getFileId() != null) {

            List<Dataset> fileDatasets = hibernate.session().createQuery("from Dataset where file=:file", Dataset.class)
                    .setParameter("file", dataset.getFile()).list();

            // don't care about the dataset that is being deleted
            // why do we still see it?
            fileDatasets.remove(dataset);

            // there isn't anymore anyone using this file and the file-broker
            // can delete it
            if (fileDatasets.isEmpty()) {
                // remove from storage and db
                this.deleteFile(dataset.getFile());
            }

        }
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                new SessionEvent(sessionId, ResourceType.DATASET, dataset.getDatasetId(), EventType.DELETE),
                hibernate.session());
    }

    public void deleteJob(Job job, UUID sessionId, org.hibernate.Session hibernateSession) {
        HibernateUtil.delete(job, job.getJobIdPair(), hibernateSession);
        SessionEvent event = new SessionEvent(sessionId, ResourceType.JOB, job.getJobId(), EventType.DELETE,
                job.getState());
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(), event, hibernateSession);
    }

    /**
     * Get requested dataset
     * 
     * This must return only dataset if it really is in the session of sesssionId.
     * Having the both IDs in the query verifies this in the current DB schema.
     * RuleTable.checkDatasetAuthorization() trusts this.
     * 
     * Junit test in SessionDatasetResourceTest.get() follows that this assumption
     * is not broken by accident.
     * 
     * @param sessionId
     * @param datasetId
     * @param hibernateSession
     * @return
     */
    public static Dataset getDataset(UUID sessionId, UUID datasetId, org.hibernate.Session hibernateSession) {

        Dataset dataset = hibernateSession.find(Dataset.class, new DatasetIdPair(sessionId, datasetId));
        return dataset;
    }

    public static List<Dataset> getDatasets(org.hibernate.Session hibernateSession, Session session) {

        CriteriaBuilder cb = hibernateSession.getCriteriaBuilder();
        CriteriaQuery<Dataset> c = cb.createQuery(Dataset.class);
        Root<Dataset> r = c.from(Dataset.class);
        r.fetch("file", JoinType.LEFT);
        c.select(r);
        c.where(cb.equal(r.get("datasetIdPair").get("sessionId"), session.getSessionId()));
        List<Dataset> datasets = hibernateSession.createQuery(c).getResultList();

        return datasets;
    }

    public void updateDataset(Dataset newDataset, Dataset dbDataset, UUID sessionId,
            org.hibernate.Session hibernateSession) {

        removeNulCharacters(newDataset);

        FileState fileState = null;

        if (newDataset.getFile() != null) {
            if (dbDataset.getFile() == null) {
                HibernateUtil.persist(newDataset.getFile(), hibernateSession);
            } else {
                HibernateUtil.update(newDataset.getFile(), newDataset.getFile().getFileId(), hibernateSession);
            }

            fileState = newDataset.getFile().getState();
        }

        HibernateUtil.update(newDataset, newDataset.getDatasetIdPair(), hibernateSession);
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                new SessionEvent(sessionId, ResourceType.DATASET, newDataset.getDatasetId(), EventType.UPDATE,
                        fileState),
                hibernateSession);
    }

    public void createDataset(Dataset dataset, UUID sessionId, org.hibernate.Session hibernateSession) {

        removeNulCharacters(dataset);

        checkFileModification(dataset, hibernateSession);

        FileState fileState = null;

        if (dataset.getFile() != null) {
            // why CascadeType.PERSIST isn't enough?
            HibernateUtil.persist(dataset.getFile(), hibernateSession);

            fileState = dataset.getFile().getState();
        }
        HibernateUtil.persist(dataset, hibernateSession);
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                new SessionEvent(sessionId, ResourceType.DATASET, dataset.getDatasetId(), EventType.CREATE, fileState),
                hibernateSession);
    }

    public void checkFileModification(Dataset dataset, org.hibernate.Session hibernateSession) {
        // if the file exists, don't allow it to be modified
        if (FileUtils.isEmpty(dataset.getFile())) {
            return;
        }
        File dbFile = hibernateSession.find(File.class, dataset.getFile().getFileId());
        if (dbFile != null) {
            if (!dbFile.equals(dataset.getFile())) {
                throw new ForbiddenException("modification of existing file is forbidden");
            }
            dataset.setFile(dbFile);
        }
    }

    public static Job getJob(UUID sessionId, UUID jobId, org.hibernate.Session hibernateSession) {

        return hibernateSession.find(Job.class, new JobIdPair(sessionId, jobId));
    }

    public static List<UUID> getJobIds(org.hibernate.Session hibernateSession, Session session) {

        CriteriaBuilder cb = hibernateSession.getCriteriaBuilder();
        CriteriaQuery<Object[]> c = cb.createQuery(Object[].class);
        Root<Job> r = c.from(Job.class);

        c.select(
                r.get("jobIdPair").get("jobId"));
        c.where(cb.equal(
                r.get("jobIdPair").get("sessionId"),
                session.getSessionId()));

        List<Object[]> rows = hibernateSession.createQuery(c).getResultList();

        List<UUID> jobIds = rows.stream()
                .map(row -> (UUID) row[0])
                .collect(Collectors.toList());

        return jobIds;
    }

    public static List<Job> getJobs(org.hibernate.Session hibernateSession, Session session, List<UUID> jobIds) {

        List<JobIdPair> jobIdPairs = jobIds.stream()
                .map(jobId -> new JobIdPair(session.getSessionId(), jobId))
                .collect(Collectors.toList());

        return hibernateSession
                .byMultipleIds(Job.class)
                .multiLoad(jobIdPairs);
    }

    public static List<Job> getJobs(org.hibernate.Session hibernateSession, Session session) {

        CriteriaBuilder cb = hibernateSession.getCriteriaBuilder();
        CriteriaQuery<Job> c = cb.createQuery(Job.class);
        Root<Job> r = c.from(Job.class);
        c.select(r);
        c.where(cb.equal(r.get("jobIdPair").get("sessionId"), session.getSessionId()));
        List<Job> jobs = hibernateSession.createQuery(c).getResultList();

        return jobs;
    }

    public void createJob(Job job, UUID sessionId, org.hibernate.Session hibernateSession) {
        removeNulCharacters(job);
        HibernateUtil.persist(job, hibernateSession);
        SessionEvent event = new SessionEvent(sessionId, ResourceType.JOB, job.getJobId(), EventType.CREATE,
                job.getState());
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(), event, hibernateSession);
    }

    public void updateJob(Job job, UUID sessionId, org.hibernate.Session hibernateSession) {
        removeNulCharacters(job);
        HibernateUtil.update(job, job.getJobIdPair(), hibernateSession);
        SessionEvent event = new SessionEvent(sessionId, ResourceType.JOB, job.getJobId(), EventType.UPDATE,
                job.getState());
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(), event, hibernateSession);
    }

    private void removeNulCharacters(Job job) {
        String id = " of job " + job.getJobId();
        job.setScreenOutput(removeNulCharacters(job.getScreenOutput(), "screen output" + id));
        job.setStateDetail(removeNulCharacters(job.getStateDetail(), "state detail" + id));
        job.setSourceCode(removeNulCharacters(job.getSourceCode(), "source code" + id));
        job.setToolDescription(removeNulCharacters(job.getToolDescription(), "tool description" + id));

        // jsonb columns can't store NUL characters (\u0000) either
        if (job.getParameters() != null) {
            for (Parameter p : job.getParameters()) {
                String pid = " of parameter " + p.getParameterId() + id;
                p.setValue(removeNulCharacters(p.getValue(), "value" + pid));
                p.setDisplayName(removeNulCharacters(p.getDisplayName(), "display name" + pid));
                p.setDescription(removeNulCharacters(p.getDescription(), "description" + pid));
            }
        }
        if (job.getInputs() != null) {
            for (Input i : job.getInputs()) {
                String iid = " of input " + i.getInputId() + id;
                i.setDisplayName(removeNulCharacters(i.getDisplayName(), "display name" + iid));
                i.setDatasetName(removeNulCharacters(i.getDatasetName(), "dataset name" + iid));
                i.setDescription(removeNulCharacters(i.getDescription(), "description" + iid));
            }
        }
        if (job.getOutputs() != null) {
            for (Output o : job.getOutputs()) {
                o.setDisplayName(removeNulCharacters(o.getDisplayName(),
                        "display name of output " + o.getOutputId() + id));
            }
        }
        removeNulCharacters(job.getMetadataFiles(), id);
    }

    private void removeNulCharacters(Dataset dataset) {
        String id = " of dataset " + dataset.getDatasetId();
        dataset.setNotes(removeNulCharacters(dataset.getNotes(), "notes" + id));
        removeNulCharacters(dataset.getMetadataFiles(), id);
    }

    private static void removeNulCharacters(List<MetadataFile> metadataFiles, String id) {
        if (metadataFiles == null) {
            return;
        }
        for (MetadataFile f : metadataFiles) {
            String fid = " of metadata file " + f.getName() + id;
            f.setContent(removeNulCharacters(f.getContent(), "content" + fid));
            f.setName(removeNulCharacters(f.getName(), "name" + fid));
        }
    }

    /**
     * Postgres text can't store NUL characters, but a tool's screen output may contain them, and so
     * may the error message that comp takes from it, or an old session from a zip file. Remove them,
     * so that the update doesn't fail and e.g. lose the job's results.
     */
    private static String removeNulCharacters(String text, String description) {
        if (text == null || text.indexOf('\0') < 0) {
            return text;
        }
        String cleaned = text.replace("\0", "");
        logger.warn("removed " + (text.length() - cleaned.length()) + " NUL characters from the " + description);
        return cleaned;
    }

    public void createSession(Session session, Rule auth, org.hibernate.Session hibernateSession) {
        session.setNotes(removeNulCharacters(session.getNotes(), "notes of session " + session.getSessionId()));
        HibernateUtil.persist(session, hibernateSession);

        createRule(auth, session);

        UUID sessionId = session.getSessionId();
        SessionEvent event = new SessionEvent(sessionId, ResourceType.SESSION, sessionId, EventType.CREATE,
                session.getState());
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(), event, hibernateSession);
    }

    public UUID createRule(Rule newRule, Session session) {

        // it doesn't make sense to share to null
        if (newRule.getUsername() == null) {
            throw new BadRequestException("username cannot be null");
        }

        newRule.setRuleId(RestUtils.createUUID());

        // make sure a hostile client doesn't set the session
        newRule.setSession(session);

        newRule.setCreated(Instant.now());

        ruleTable.save(newRule, hibernate.session());

        publishRuleEvent(session.getSessionId(), session.getRules(), newRule, EventType.CREATE);

        return newRule.getRuleId();
    }

    public List<Session> getSessions(String userId) {
        List<Rule> rules = hibernate.session().createQuery("from Rule where username=:username", Rule.class)
                .setParameter("username", userId).list();

        List<Session> sessions = rules.stream().map(rule -> rule.getSession()).collect(Collectors.toList());
        return sessions;
    }

    public void sessionModified(Session session, org.hibernate.Session hibernateSession) {
        // the state in the object is from the start of this request, so this check
        // only saves the db update for the sessions that aren't temporary, which is
        // most of them
        if (SessionState.TEMPORARY_UNMODIFIED == session.getState()) {
            // the db decides: a PUT that saved the session (READY) in between must not
            // be undone
            setSessionState(session, SessionState.TEMPORARY_MODIFIED, SessionState.TEMPORARY_UNMODIFIED,
                    hibernateSession);
        }
    }

    public List<File> getFiles(@NotNull String storageId, FileState state, SecurityContext sc) {

        if (state == null) {
            return hibernate.session().createQuery("from File where storage=:storage", File.class)
                    .setParameter("storage", storageId).list();
        } else {
            List<File> files = hibernate.session()
                    .createQuery("from File where storage=:storage and state=:state", File.class)
                    .setParameter("storage", storageId)
                    .setParameter("state", state).list();

            if (state == FileState.COMPLETE) {
                // let's assume all old Files in null state are COMPLETE
                List<File> nullStates = hibernate.session()
                        .createQuery("from File where storage=:storage and state is NULL", File.class)
                        .setParameter("storage", storageId).list();
                files.addAll(nullStates);
            }

            return files;
        }
    }

    public void update(File file) {
        HibernateUtil.update(file, file.getFileId(), hibernate.session());
    }

    public File getFile(@NotNull UUID fileId, SecurityContext sc) {

        File file = hibernate.session().find(File.class, fileId);

        return file;
    }

    /**
     * Delete File and remove Datasets which reference it
     * 
     * Usually the file is removed when the last Dataset is removed. This method
     * should be used only for clean-up purposes, e.g. to remove failed old uploads.
     * 
     * @param fileId
     */
    public void deleteFileAndDatasets(UUID fileId) {

        int datasetsDeleted = hibernate.session()
                .createQuery("delete from Dataset where file.fileId=:fileId", null)
                .setParameter("fileId", fileId)
                .executeUpdate();

        logger.info("deleted datasets referencing this file: " + datasetsDeleted);

        this.deleteFile(fileId);
    }

    /**
     * Delete File
     * 
     * It's caller's responsibility to take care of any Datasets which reference the
     * File before calling this.
     * 
     * Usually the file is removed when the last Dataset is removed. This method
     * should be used only for clean-up purposes, e.g. to remove failed old uploads.
     * 
     * @param fileId
     */
    public void deleteFile(UUID fileId) {

        logger.info("delete file " + fileId);

        File file = hibernate.session().find(File.class, fileId);

        this.deleteFile(file);
    }

    private void deleteFile(File file) {

        // delete from storage
        String json = RestUtils.asJson(file);
        publish(SessionDbTopicConfig.ALL_FILES_TOPIC,
                new SessionEvent(null, ResourceType.FILE, file.getFileId(), EventType.DELETE, null, json, null),
                hibernate.session());

        // delete from db
        HibernateUtil.delete(file, file.getFileId(), hibernate.session());
    }

    public static Label getLabel(UUID sessionId, UUID labelId, org.hibernate.Session hibernateSession) {
        return hibernateSession.find(Label.class, new LabelIdPair(sessionId, labelId));
    }

    public static List<Label> getLabels(org.hibernate.Session hibernateSession, UUID sessionId) {
        CriteriaBuilder cb = hibernateSession.getCriteriaBuilder();
        CriteriaQuery<Label> c = cb.createQuery(Label.class);
        Root<Label> r = c.from(Label.class);
        c.select(r);
        c.where(cb.equal(r.get("labelIdPair").get("sessionId"), sessionId));
        return hibernateSession.createQuery(c).getResultList();
    }

    public static long getLabelCount(org.hibernate.Session hibernateSession, UUID sessionId) {
        CriteriaBuilder cb = hibernateSession.getCriteriaBuilder();
        CriteriaQuery<Long> c = cb.createQuery(Long.class);
        Root<Label> r = c.from(Label.class);
        c.select(cb.count(r));
        c.where(cb.equal(r.get("labelIdPair").get("sessionId"), sessionId));
        return hibernateSession.createQuery(c).getSingleResult();
    }

    public void createLabel(Label label, UUID sessionId, org.hibernate.Session hibernateSession) {
        HibernateUtil.persist(label, hibernateSession);
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                new SessionEvent(sessionId, ResourceType.LABEL, label.getLabelId(), EventType.CREATE),
                hibernateSession);
    }

    public void updateLabel(Label label, UUID sessionId, org.hibernate.Session hibernateSession) {
        HibernateUtil.update(label, label.getLabelIdPair(), hibernateSession);
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                new SessionEvent(sessionId, ResourceType.LABEL, label.getLabelId(), EventType.UPDATE),
                hibernateSession);
    }

    public void deleteLabel(Label label, UUID sessionId, Session session, org.hibernate.Session hibernateSession) {
        UUID labelId = label.getLabelId();

        // scrub the labelId from every dataset in this session that references it
        for (Dataset dataset : SessionDbApi.getDatasets(hibernateSession, session)) {
            List<UUID> labelIds = dataset.getLabelIds();
            if (labelIds != null && labelIds.contains(labelId)) {
                // Detach so HibernateUtil.update's session.merge does a real
                // state copy. Otherwise the @JdbcTypeCode(JSON) list change on a
                // managed entity isn't picked up by dirty-check.
                List<UUID> updated = new ArrayList<>(labelIds);
                updated.remove(labelId);
                hibernateSession.detach(dataset);
                dataset.setLabelIds(updated);
                HibernateUtil.update(dataset, dataset.getDatasetIdPair(), hibernateSession);
                publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                        new SessionEvent(sessionId, ResourceType.DATASET, dataset.getDatasetId(), EventType.UPDATE),
                        hibernateSession);
            }
        }

        HibernateUtil.delete(label, label.getLabelIdPair(), hibernateSession);
        publish(SessionDbTopicConfig.SESSIONS_TOPIC_PREFIX + sessionId.toString(),
                new SessionEvent(sessionId, ResourceType.LABEL, labelId, EventType.DELETE),
                hibernateSession);
    }
}
