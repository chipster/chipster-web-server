package fi.csc.chipster.sessiondb.resource;

import java.util.List;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import fi.csc.chipster.auth.model.Role;
import fi.csc.chipster.sessiondb.model.News;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

@Path(NewsResource.PATH_NEWS)
public class NewsResource {

    public static final String PATH_NEWS = "news";
    private static final String UUID_REGEX = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    /**
     * The paths of the two GETs, for TokenRequestFilter: news and news/{id}
     */
    public static final String PUBLIC_PATH_REGEX = PATH_NEWS + "(/" + UUID_REGEX + ")?";

    @SuppressWarnings("unused")
    private static Logger logger = LogManager.getLogger();
    private NewsApi newsApi;

    public NewsResource(NewsApi newsApi) {
        this.newsApi = newsApi;
    }

    /*
     * Both GETs can be called without a token: SessionDb allows PUBLIC_PATH_REGEX
     * in TokenRequestFilter, and the methods allow Role.UNAUTHENTICATED. They
     * serve the news from the cache in NewsApi and have no @Transaction, so that
     * those requests don't reach the database. NewsApi reads the database in its
     * own transaction when the cache has expired.
     */

    @GET
    @Path("{id}")
    @RolesAllowed({ Role.CLIENT, Role.UNAUTHENTICATED })
    @Produces(MediaType.APPLICATION_JSON)
    public News get(@PathParam("id") UUID newsId) {

        return this.newsApi.getNewsCached(newsId);
    }

    @GET
    @RolesAllowed({ Role.CLIENT, Role.UNAUTHENTICATED })
    @Produces(MediaType.APPLICATION_JSON)
    public List<News> getAll() {

        // curl 'http://127.0.0.1:8004/news'

        return this.newsApi.getAllCached();
    }
}
