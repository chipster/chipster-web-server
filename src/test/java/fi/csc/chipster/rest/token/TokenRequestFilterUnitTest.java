package fi.csc.chipster.rest.token;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fi.csc.chipster.auth.model.Role;
import fi.csc.chipster.sessiondb.resource.NewsResource;

public class TokenRequestFilterUnitTest {

    private static final String NEWS_ID = "0b1f8e2c-7d4a-4c3e-9a51-2f6d8b7c9e10";

    /**
     * The filter with the same paths as SessionDb
     */
    private static TokenRequestFilter newsFilter() {
        // the auth client is needed only for checking tokens
        TokenRequestFilter filter = new TokenRequestFilter(null);
        filter.addUnauthenticatedGetPath(NewsResource.PATH_NEWS);
        filter.addUnauthenticatedGetPath(NewsResource.PATH_NEWS + "/" + NewsResource.UUID_REGEX);
        return filter;
    }

    @Test
    public void noUnauthenticatedByDefault() {
        TokenRequestFilter filter = new TokenRequestFilter(null);

        assertFalse(filter.isUnauthenticatedAllowed("GET", "news"));
        assertFalse(filter.isUnauthenticatedAllowed("GET", ""));
    }

    @Test
    public void allowedRoleAllowsEverything() {
        TokenRequestFilter filter = new TokenRequestFilter(null);
        filter.addAllowedRole(Role.UNAUTHENTICATED);

        assertTrue(filter.isUnauthenticatedAllowed("GET", "sessions"));
        assertTrue(filter.isUnauthenticatedAllowed("POST", "anything"));
    }

    @Test
    public void newsPaths() {
        TokenRequestFilter filter = newsFilter();

        assertTrue(filter.isUnauthenticatedAllowed("GET", "news"));
        assertTrue(filter.isUnauthenticatedAllowed("GET", "/news"));
        assertTrue(filter.isUnauthenticatedAllowed("GET", "news/" + NEWS_ID));
        assertTrue(filter.isUnauthenticatedAllowed("GET", "/news/" + NEWS_ID));
    }

    @Test
    public void onlyGet() {
        TokenRequestFilter filter = newsFilter();

        assertFalse(filter.isUnauthenticatedAllowed("POST", "news"));
        assertFalse(filter.isUnauthenticatedAllowed("PUT", "news/" + NEWS_ID));
        assertFalse(filter.isUnauthenticatedAllowed("DELETE", "news/" + NEWS_ID));
        // HEAD isn't checked: Jersey turns it into a GET before the filter runs, so
        // HEAD /news works without a token like GET /news, only without the body
    }

    @Test
    public void otherPaths() {
        TokenRequestFilter filter = newsFilter();

        assertFalse(filter.isUnauthenticatedAllowed("GET", null));
        assertFalse(filter.isUnauthenticatedAllowed("GET", ""));
        assertFalse(filter.isUnauthenticatedAllowed("GET", "sessions"));
        assertFalse(filter.isUnauthenticatedAllowed("GET", "newsletter"));
        assertFalse(filter.isUnauthenticatedAllowed("GET", "news/"));
        assertFalse(filter.isUnauthenticatedAllowed("GET", "news/not-a-uuid"));
        assertFalse(filter.isUnauthenticatedAllowed("GET", "news/" + NEWS_ID + "/x"));
        assertFalse(filter.isUnauthenticatedAllowed("GET", "news/../sessions"));
        assertFalse(filter.isUnauthenticatedAllowed("GET", "sessions/news"));
        assertFalse(filter.isUnauthenticatedAllowed("GET", "news;x=y"));
    }
}
