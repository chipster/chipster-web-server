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
 * The admin API runs in its own server with its own filter, so
 * SessionDbAdminResource isn't checked here.
 */
public class SessionDbRolesAllowedUnitTest {

    private static final String PACKAGE = SessionResource.class.getPackageName();

    private static final Set<Class<?>> EXCLUDED = Set.of(SessionDbAdminResource.class);

    @Test
    public void everyEndpointHasRolesAllowed() throws Exception {
        List<Method> endpoints = getEndpoints();

        assertFalse(endpoints.isEmpty(), "no endpoints found in package " + PACKAGE);

        Set<String> missing = endpoints.stream()
                .filter(m -> getRoles(m) == null)
                .map(m -> name(m))
                .collect(Collectors.toCollection(TreeSet::new));

        assertEquals(Collections.emptySet(), missing, "endpoints without @RolesAllowed");
    }

    @Test
    public void onlyNewsAllowsUnauthenticated() throws Exception {
        Set<String> unauthenticated = getEndpoints().stream()
                .filter(m -> getRoles(m) != null && getRoles(m).contains(Role.UNAUTHENTICATED))
                .map(m -> name(m))
                .collect(Collectors.toCollection(TreeSet::new));

        assertEquals(new TreeSet<>(Set.of("NewsResource.get", "NewsResource.getAll")), unauthenticated);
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
        Class<?> cls = method.getDeclaringClass();
        if (cls.isAnnotationPresent(DenyAll.class)) {
            return List.of();
        }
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
            if (EXCLUDED.contains(cls)) {
                continue;
            }
            for (Method method : cls.getDeclaredMethods()) {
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
