package fi.csc.chipster.sessiondb.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import fi.csc.chipster.auth.model.Role;
import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.HttpMethod;

/**
 * Every endpoint of the session-db API must say who can call it
 *
 * TokenRequestFilter of session-db lets requests without a token through only
 * to the news paths (see SessionDb). Everywhere else the filter is the first
 * check and the @RolesAllowed of the resource method the second. This test
 * keeps the second check in place: an endpoint without @RolesAllowed would
 * be open to every logged-in user and token type.
 *
 * The admin API runs in its own server, whose filter lets requests without a
 * token through to every path for the health checks, so there @RolesAllowed is
 * the only check. SessionDbAdminResource is included, with the endpoints it
 * inherits from AdminResource.
 */
public class SessionDbRolesAllowedUnitTest {

    private static final String PACKAGE = SessionResource.class.getPackageName();

    /**
     * The health check of the admin servers, open on purpose
     */
    private static final Set<String> OPEN = Set.of("AdminResource.getAlive");

    @Test
    public void everyEndpointHasRolesAllowed() throws Exception {
        List<Method> endpoints = getEndpoints();

        assertFalse(endpoints.isEmpty(), "no endpoints found in package " + PACKAGE);

        Set<String> missing = endpoints.stream()
                .filter(m -> getRoles(m) == null)
                .map(m -> name(m))
                .filter(name -> !OPEN.contains(name))
                .collect(Collectors.toCollection(TreeSet::new));

        assertEquals(Set.of(), missing, "endpoints without @RolesAllowed");
    }

    @Test
    public void onlyNewsAllowsUnauthenticated() throws Exception {
        Set<String> unauthenticated = getEndpoints().stream()
                .filter(m -> {
                    List<String> roles = getRoles(m);
                    return roles != null && roles.contains(Role.UNAUTHENTICATED);
                })
                .map(m -> name(m))
                .collect(Collectors.toCollection(TreeSet::new));

        assertEquals(Set.of("NewsResource.get", "NewsResource.getAll"), unauthenticated);
    }

    /**
     * The roles of an endpoint like RolesAllowedDynamicFeature decides them
     *
     * @return the roles, an empty list for @DenyAll, or null when there is no
     *         @RolesAllowed or the endpoint is open with @PermitAll
     */
    private static List<String> getRoles(Method method) {
        // the annotations of the method override the ones of the class
        if (method.isAnnotationPresent(DenyAll.class)) {
            return List.of();
        }
        if (method.isAnnotationPresent(RolesAllowed.class)) {
            return Arrays.asList(method.getAnnotation(RolesAllowed.class).value());
        }
        if (method.isAnnotationPresent(PermitAll.class)) {
            return null;
        }
        // Jersey ignores @DenyAll on a class, so it doesn't close the endpoint
        Class<?> cls = method.getDeclaringClass();
        if (cls.isAnnotationPresent(RolesAllowed.class)) {
            return Arrays.asList(cls.getAnnotation(RolesAllowed.class).value());
        }
        return null;
    }

    private static String name(Method method) {
        return method.getDeclaringClass().getSimpleName() + "." + method.getName();
    }

    private static List<Method> getEndpoints() throws IOException, URISyntaxException, ClassNotFoundException {
        List<Method> endpoints = new ArrayList<>();
        for (Class<?> cls : getClasses()) {
            // getMethods() has the inherited endpoints too
            for (Method method : cls.getMethods()) {
                if (isEndpoint(method)) {
                    endpoints.add(method);
                }
            }
        }
        return endpoints;
    }

    private static boolean isEndpoint(Method method) {
        for (Annotation annotation : method.getAnnotations()) {
            if (annotation.annotationType().isAnnotationPresent(HttpMethod.class)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The classes of the package in the class directories, i.e. when the tests run
     * with Gradle or in the IDE
     */
    private static List<Class<?>> getClasses() throws IOException, URISyntaxException, ClassNotFoundException {
        ClassLoader classLoader = SessionDbRolesAllowedUnitTest.class.getClassLoader();
        List<Class<?>> classes = new ArrayList<>();

        for (URL url : Collections.list(classLoader.getResources(PACKAGE.replace('.', '/')))) {
            if (!"file".equals(url.getProtocol())) {
                continue;
            }
            File[] files = new File(url.toURI()).listFiles();
            if (files == null) {
                continue;
            }
            for (File file : files) {
                String fileName = file.getName();
                if (fileName.endsWith(".class")) {
                    String className = PACKAGE + "." + fileName.substring(0, fileName.length() - ".class".length());
                    classes.add(Class.forName(className, false, classLoader));
                }
            }
        }
        return classes;
    }
}
