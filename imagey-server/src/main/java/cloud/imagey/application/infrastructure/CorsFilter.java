/*
 * This file is part of Imagey.
 *
 * Imagey is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Imagey is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Imagey.  If not, see <http://www.gnu.org/licenses/>.
 */
package cloud.imagey.application.infrastructure;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.ext.Provider;

import org.eclipse.microprofile.config.inject.ConfigProperty;

import cloud.imagey.application.authentication.GuestPolicy;
import cloud.imagey.domain.federation.FederationSettings;
import cloud.imagey.domain.user.DomainName;

@Provider
@ApplicationScoped
public class CorsFilter implements ContainerResponseFilter {

    /**
     * The headers of a guest response (a foreign origin, ADR 0013 A4). Public so that a filter that
     * answers before JAX-RS (GuestBodyLimitFilter) can set the same ones: without them the browser
     * hides the status from the guest's client.
     */
    public static final Map<String, String> GUEST_HEADERS = Map.of(
        "Access-Control-Allow-Origin", "*",
        "Access-Control-Allow-Methods", "GET, HEAD, POST, PUT, DELETE, OPTIONS",
        "Access-Control-Allow-Headers", "authorization, content-type, access-path, if-match, prefer, notify",
        "Access-Control-Expose-Headers", "ETag, Location, Last-Modified",
        "Access-Control-Max-Age", "7200",
        "Vary", "Origin");

    @Inject
    private DomainNameProvider domainNameProvider;

    @Inject
    @ConfigProperty(name = "secure-doc.urls")
    private List<DomainName> allowedUrls;

    @Inject
    private FederationSettings federationSettings;

    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) throws IOException {

        DomainName domain = domainNameProvider.getDomainName(requestContext);
        if (isPublicRequest(requestContext)) {
            addPublicHeaders(responseContext);
        } else if (allowedUrls.contains(domain)) {
            addCredentialsHeaders(responseContext, domain);
        } else if (isGuestRequest(requestContext)) {
            addGuestHeaders(responseContext);
        }
    }

    // A route that is public to every origin (the federation key, ADR 0013 A9), also to the own ones.
    // It must be decided first, so that there is never a second Access-Control-Allow-Origin.
    private boolean isPublicRequest(ContainerRequestContext requestContext) {
        return federationSettings.enabled()
            && GuestPolicy.isPublicRoute(effectiveMethod(requestContext), pathSegments(requestContext));
    }

    private void addPublicHeaders(ContainerResponseContext responseContext) {
        responseContext.getHeaders().add("Access-Control-Allow-Origin", "*");
        responseContext.getHeaders().add("Access-Control-Allow-Methods", "GET, HEAD, POST, OPTIONS");
        responseContext.getHeaders().add("Access-Control-Allow-Headers", "content-type");
        responseContext.getHeaders().add("Access-Control-Max-Age", "7200");
        responseContext.getHeaders().add("Vary", "Origin");
    }

    private void addCredentialsHeaders(ContainerResponseContext responseContext, DomainName domain) {
        responseContext.getHeaders().add("Access-Control-Allow-Origin", domain.value());

        responseContext.getHeaders().add("Access-Control-Allow-Credentials", "true");
        responseContext.getHeaders().add(
            "Access-Control-Allow-Headers",
            "origin, content-type, accept, authorization, if-match, access-path, prefer, notify");
        responseContext.getHeaders().add("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS, HEAD");
        responseContext.getHeaders().add("Access-Control-Expose-Headers", "Location, ETag, Last-Modified");
    }

    // A foreign origin (ADR 0013 A4): any origin may call the guest routes, but never with
    // credentials - a guest authenticates with a bearer token, so the wildcard is safe.
    private boolean isGuestRequest(ContainerRequestContext requestContext) {
        return federationSettings.enabled()
            && requestContext.getHeaderString("Origin") != null
            && GuestPolicy.isGuestRoute(effectiveMethod(requestContext), pathSegments(requestContext));
    }

    private void addGuestHeaders(ContainerResponseContext responseContext) {
        GUEST_HEADERS.forEach((name, value) -> responseContext.getHeaders().add(name, value));
    }

    /** The method the browser is going to use: for a preflight the one it asks about. */
    static String effectiveMethod(ContainerRequestContext requestContext) {
        String method = requestContext.getMethod();
        String requested = requestContext.getHeaderString("Access-Control-Request-Method");
        return "OPTIONS".equals(method) && requested != null ? requested : method;
    }

    static List<String> pathSegments(ContainerRequestContext requestContext) {
        return requestContext.getUriInfo().getPathSegments().stream().map(PathSegment::getPath).toList();
    }
}
