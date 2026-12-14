package fi.csc.chipster.sessiondb.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import fi.csc.chipster.sessiondb.model.News;
import jakarta.ws.rs.NotFoundException;

/**
 * The news cache in NewsApi, without a database: loadAll() is replaced with a
 * counter
 */
public class NewsApiUnitTest {

    private static class CountingNewsApi extends NewsApi {

        int loads = 0;
        List<News> newsInDb = new ArrayList<>();

        CountingNewsApi(long cacheMaxAgeMs) {
            super(null, null, cacheMaxAgeMs);
        }

        @Override
        protected List<News> loadAll() {
            loads++;
            return new ArrayList<>(newsInDb);
        }
    }

    private static News news() {
        News news = new News();
        news.setNewsId(UUID.randomUUID());
        return news;
    }

    @Test
    public void servedFromCache() {
        CountingNewsApi api = new CountingNewsApi(NewsApi.CACHE_MAX_AGE_MS);
        api.newsInDb.add(news());

        List<News> first = api.getAllCached();
        List<News> second = api.getAllCached();

        assertEquals(1, api.loads);
        assertSame(first, second);
        assertEquals(api.newsInDb.get(0).getNewsId(), first.get(0).getNewsId());
    }

    @Test
    public void expires() {
        // every request is older than the max age
        CountingNewsApi api = new CountingNewsApi(0);

        api.getAllCached();
        api.getAllCached();

        assertEquals(2, api.loads);
    }

    @Test
    public void clearedByWrite() {
        CountingNewsApi api = new CountingNewsApi(NewsApi.CACHE_MAX_AGE_MS);
        api.newsInDb.add(news());

        api.getAllCached();
        // like create(), update() and delete() after their database write
        api.newsInDb.add(news());
        api.clearCache();

        assertEquals(2, api.getAllCached().size());
        assertEquals(2, api.loads);
    }

    @Test
    public void byId() {
        CountingNewsApi api = new CountingNewsApi(NewsApi.CACHE_MAX_AGE_MS);
        News news = news();
        api.newsInDb.add(news);
        api.newsInDb.add(news());

        assertSame(api.getAllCached().get(0), api.getNewsCached(news.getNewsId()));
        assertThrows(NotFoundException.class, () -> api.getNewsCached(UUID.randomUUID()));

        // both from the same cache
        assertEquals(1, api.loads);
    }

    @Test
    public void concurrentMissesLoadOnce() throws Exception {
        int threads = 20;
        CountDownLatch allWaiting = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);

        // a slow load, so that all threads find the cache empty before it's filled
        CountingNewsApi api = new CountingNewsApi(NewsApi.CACHE_MAX_AGE_MS) {
            @Override
            protected List<News> loadAll() {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
                return super.loadAll();
            }
        };

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<News>>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(executor.submit(() -> {
                    allWaiting.countDown();
                    go.await();
                    return api.getAllCached();
                }));
            }
            allWaiting.await(10, TimeUnit.SECONDS);
            go.countDown();

            List<News> first = results.get(0).get(10, TimeUnit.SECONDS);
            for (Future<List<News>> result : results) {
                assertSame(first, result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, api.loads);
    }

    @Test
    public void unmodifiable() {
        CountingNewsApi api = new CountingNewsApi(NewsApi.CACHE_MAX_AGE_MS);

        assertThrows(UnsupportedOperationException.class, () -> api.getAllCached().add(news()));
    }
}
