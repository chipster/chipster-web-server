package fi.csc.chipster.sessiondb.resource;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.NoResultException;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.SessionEventListener;

import fi.csc.chipster.rest.hibernate.HibernateUtil;
import fi.csc.chipster.sessiondb.SessionDbTopicConfig;
import fi.csc.chipster.sessiondb.model.News;
import fi.csc.chipster.sessiondb.model.SessionEvent;
import fi.csc.chipster.sessiondb.model.SessionEvent.EventType;
import fi.csc.chipster.sessiondb.model.SessionEvent.ResourceType;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;

@Path("news")
public class NewsApi {

    /**
     * How long the news are served from memory before they are read from the
     * database again. The news can be read without logging in, so the cache keeps
     * the anonymous requests away from the database. The writes clear the cache,
     * so an edit is visible as soon as its request has returned.
     */
    public static final long CACHE_MAX_AGE_MS = 1000;

    @SuppressWarnings("unused")
    private static Logger logger = LogManager.getLogger();

    private HibernateUtil hibernate;

    private SessionDbApi sessionDbApi;

    private Set<String> topicsToSkip = new HashSet<>() {
        {
            add(SessionDbTopicConfig.ALL_JOBS_TOPIC);
            add(SessionDbTopicConfig.ALL_FILES_TOPIC);
        }
    };

    private record CachedNews(List<News> news, long createdNanos) {
    }

    private final long cacheMaxAgeNanos;
    private CachedNews cache;

    public NewsApi(HibernateUtil hibernate, SessionDbApi sessionDbApi) {
        this(hibernate, sessionDbApi, CACHE_MAX_AGE_MS);
    }

    /**
     * For tests: the cache expires after cacheMaxAgeMs milliseconds
     */
    NewsApi(HibernateUtil hibernate, SessionDbApi sessionDbApi, long cacheMaxAgeMs) {
        this.hibernate = hibernate;
        this.sessionDbApi = sessionDbApi;
        this.cacheMaxAgeNanos = TimeUnit.MILLISECONDS.toNanos(cacheMaxAgeMs);
    }

    /**
     * All news, at most CACHE_MAX_AGE_MS old
     * 
     * Reads the database in a transaction of its own when the cache has expired,
     * so the caller must not have one, i.e. no @Transaction on the resource
     * method. Synchronized, so that a burst of requests at the expiry runs one
     * query and the rest get its result. The same lock makes a write's commit
     * wait for a query that is running, which is fine for a query this small.
     * The list is unmodifiable, because it's shared by all requests.
     */
    public synchronized List<News> getAllCached() {

        if (this.cache == null || System.nanoTime() - this.cache.createdNanos() >= this.cacheMaxAgeNanos) {
            this.cache = new CachedNews(Collections.unmodifiableList(loadAll()), System.nanoTime());
        }

        return this.cache.news();
    }

    /**
     * Forget the cached news, so that the next request reads the database
     */
    protected synchronized void clearCache() {
        this.cache = null;
    }

    /**
     * Forget the cached news when the transaction of the current request has
     * completed
     * 
     * The writes commit in HibernateResponseFilter, after the resource method has
     * returned. Clearing the cache only then makes sure that nothing reads the
     * old list into the cache in between, and the writer's own next request,
     * which comes after the response, sees the change.
     * 
     * Call this before publishAllTopics(): Hibernate runs the listeners in the
     * order they were added, so the cache must be cleared before the event
     * makes the browsers read the news again.
     */
    private void clearCacheAfterTransaction() {
        hibernate.session().addEventListeners(new SessionEventListener() {
            @Override
            public void transactionCompletion(boolean successful) {
                clearCache();
            }
        });
    }

    /**
     * One news item from the same cache as getAllCached()
     */
    public News getNewsCached(UUID newsId) {

        return getAllCached().stream()
                .filter(news -> newsId.equals(news.getNewsId()))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("news not found"));
    }

    /**
     * Read all news from the database for the cache. Tests override this.
     */
    protected List<News> loadAll() {

        List<News> newsList = this.hibernate.runInTransaction(hibernateSession -> {
            CriteriaQuery<News> c = hibernateSession.getCriteriaBuilder().createQuery(News.class);
            c.from(News.class);
            return hibernateSession.createQuery(c).getResultList();
        });

        if (newsList == null) {
            // runInTransaction() has logged the exception
            throw new InternalServerErrorException("reading the news failed");
        }

        return newsList;
    }

    public void create(News news) {

        HibernateUtil.persist(news, hibernate.session());
        clearCacheAfterTransaction();

        SessionEvent event = new SessionEvent(null, ResourceType.NEWS, news.getNewsId(), EventType.CREATE, null);
        sessionDbApi.publishAllTopics(event, hibernate.session(), this.topicsToSkip);
    }

    public void update(News news) {

        HibernateUtil.update(news, news.getNewsId(), hibernate.session());
        clearCacheAfterTransaction();

        SessionEvent event = new SessionEvent(null, ResourceType.NEWS, news.getNewsId(), EventType.UPDATE, null);
        sessionDbApi.publishAllTopics(event, hibernate.session(), this.topicsToSkip);
    }

    /**
     * One news item from the database in the transaction of the current request
     */
    public News getNews(UUID newsId) {

        try {
            CriteriaBuilder cb = hibernate.session().getCriteriaBuilder();
            CriteriaQuery<News> c = cb.createQuery(News.class);
            Root<News> r = c.from(News.class);
            c.where(cb.equal(r.get("newsId"), newsId));
            return hibernate.getEntityManager().createQuery(c).getSingleResult();

        } catch (NoResultException e) {
            throw new NotFoundException("news not found");
        }
    }

    public void delete(UUID id) {

        News dbNews = getNews(id);

        HibernateUtil.delete(dbNews, id, hibernate.session());
        clearCacheAfterTransaction();

        SessionEvent event = new SessionEvent(null, ResourceType.NEWS, id, EventType.DELETE, null);
        sessionDbApi.publishAllTopics(event, hibernate.session(), this.topicsToSkip);
    }
}
