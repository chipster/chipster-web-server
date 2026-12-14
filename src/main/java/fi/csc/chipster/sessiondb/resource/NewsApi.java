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
    private volatile CachedNews cache;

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
     * method. The list is unmodifiable, because it's shared by all requests.
     */
    public List<News> getAllCached() {

        CachedNews current = this.cache;

        if (isExpired(current)) {
            // only one thread loads, the others wait for it and get its result
            synchronized (this) {
                current = this.cache;
                if (isExpired(current)) {
                    current = new CachedNews(Collections.unmodifiableList(loadAll()), System.nanoTime());
                    this.cache = current;
                }
            }
        }

        return current.news();
    }

    private boolean isExpired(CachedNews cached) {
        return cached == null || System.nanoTime() - cached.createdNanos() >= this.cacheMaxAgeNanos;
    }

    /**
     * Forget the cached news, so that the next request reads the database
     * 
     * The writes call this before the transaction of their request commits (in
     * HibernateResponseFilter), so a read that happens to run in between can
     * cache the old list for one more CACHE_MAX_AGE_MS. The writer's own next
     * request comes after the commit and sees the change.
     */
    protected void clearCache() {
        this.cache = null;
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

        List<News> newsList = this.hibernate.runInTransaction(hibernateSession -> getAll());

        if (newsList == null) {
            // runInTransaction() has logged the exception
            throw new InternalServerErrorException("reading the news failed");
        }

        return newsList;
    }

    /**
     * All news from the database in the transaction of the current request
     */
    public List<News> getAll() {

        CriteriaBuilder cb = hibernate.session().getCriteriaBuilder();
        CriteriaQuery<News> c = cb.createQuery(News.class);
        c.from(News.class);
        List<News> newsList = hibernate.getEntityManager().createQuery(c).getResultList();

        return newsList;
    }

    public void create(News news) {

        HibernateUtil.persist(news, hibernate.session());
        clearCache();

        SessionEvent event = new SessionEvent(null, ResourceType.NEWS, news.getNewsId(), EventType.CREATE, null);
        sessionDbApi.publishAllTopics(event, hibernate.session(), this.topicsToSkip);
    }

    public void update(News news) {

        HibernateUtil.update(news, news.getNewsId(), hibernate.session());
        clearCache();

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
        clearCache();

        SessionEvent event = new SessionEvent(null, ResourceType.NEWS, id, EventType.DELETE, null);
        sessionDbApi.publishAllTopics(event, hibernate.session(), this.topicsToSkip);
    }
}
