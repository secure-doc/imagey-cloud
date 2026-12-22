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
package cloud.imagey.application.authentication;

import static cloud.imagey.application.authentication.DefaultSecurityContext.forGuest;
import static cloud.imagey.application.authentication.DefaultSecurityContext.forPrincipal;
import static jakarta.ws.rs.Priorities.AUTHENTICATION;
import static java.util.Optional.ofNullable;

import java.io.IOException;
import java.security.Principal;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Provider;

import cloud.imagey.domain.contact.ContactService;
import cloud.imagey.domain.document.AccessPath;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.federation.FederationSettings;
import cloud.imagey.domain.token.DecodedToken;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.token.TokenService.TokenType;
import cloud.imagey.domain.user.AccountService;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;
import cloud.imagey.infrastructure.common.BoundedLruCache;

@Provider
@ApplicationScoped
@Priority(AUTHENTICATION)
public class RolesFilter implements ContainerRequestFilter {

    private static final int MEMBERSHIP_CACHE_SIZE = 10_000;
    // {owner}/documents/{chatId}/messages
    private static final int MESSAGES_SEGMENT_INDEX = 3;
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    // Signing in needs the keys of the account; the rest is closed while it is locked (ADR 0024).
    private static final Pattern OPEN_WHILE_LOCKED =
        Pattern.compile("GET (status|public-keys/.*|devices(/.*)?)|DELETE deletion");
    // The first segments of the routes that are not the tree of a user.
    private static final Set<String> NO_USER_TREE = Set.of("verifications", "federation", "push");
    private static final int LOCKED = 423;
    private static final int GONE = 410;
    // {owner}/documents/{documentId}
    private static final int DOCUMENT_SEGMENTS = 3;

    // Positive member decisions per (owner, document, caller). Negatives are never cached - a
    // well-behaved client only asks for documents it can see, so denials are rare, and not caching
    // them means a newly granted key is picked up on the next request. No invalidation is needed:
    // key slots are write-once (see DocumentRepository.persist), so a key add can only *grant* a
    // path, never take one away. A future key/document deletion would break that and need the
    // cache cleared.
    private final BoundedLruCache<User, DocumentId, User, Boolean> membershipCache =
        new BoundedLruCache<>(MEMBERSHIP_CACHE_SIZE);

    @Inject
    private TokenService tokenService;
    @Inject
    private DocumentRepository documentRepository;
    @Inject
    private ContactService contactService;
    @Inject
    private HttpServletRequest request;
    @Inject
    private FederationSettings federationSettings;
    @Inject
    private AccountService accountService;

    @Override
    public void filter(ContainerRequestContext requestContext) throws IOException {
        // Parse the Access-Path proof hint once, here: a malformed header is a 400 before the
        // resource runs (see AccessPath.parse -> ValidationException), and both the "member" check
        // below and DocumentResource.uploadDocument read the parsed value off this attribute.
        request.setAttribute(AccessPath.class.getName(),
            AccessPath.parse(requestContext.getHeaderString(AccessPath.HEADER)));
        Optional<DecodedToken> decodedToken = authenticate(requestContext);
        SessionDevice.set(request, decodedToken.flatMap(DecodedToken::device));
        SessionGuest.set(request, decodedToken.flatMap(DecodedToken::guestDomain));
        SessionAuthTime.set(request, decodedToken.flatMap(DecodedToken::authTime));
        if (decodedToken.isPresent() && isLockedOut(requestContext, decodedToken.get())) {
            requestContext.abortWith(Response.status(LOCKED).build());
            return;
        }
        Optional<Response> moved = movedDocument(requestContext);
        if (moved.isPresent()) {
            requestContext.abortWith(moved.get());
            return;
        }
        setupPrincipal(requestContext, decodedToken);
    }

    // ADR 0024: a chat or group adopted from an account that is leaving is gone from its tree: 410 and where
    // it went, for the clients that still look there. Only worth a look while the account is still locked.
    private Optional<Response> movedDocument(ContainerRequestContext requestContext) {
        List<String> segments = pathSegments(requestContext.getUriInfo());
        boolean read = SAFE_METHODS.contains(requestContext.getMethod());
        if (!read || segments.size() < DOCUMENT_SEGMENTS || !"documents".equals(segments.get(1))) {
            return Optional.empty();
        }
        User owner = new User(new UserId(segments.get(0)));
        return Optional.of(owner).filter(accountService::isLocked)
            .flatMap(o -> documentRepository.findMovedTo(o, new DocumentId(segments.get(2))))
            .map(newOwner -> Response.status(GONE)
                .header("Location", "/users/" + newOwner.id().id() + "/documents/" + segments.get(2)).build());
    }

    // ADR 0024: an account scheduled for deletion is locked. Its owner may only look at its status and
    // cancel the deletion; everybody else may still read what it owns (to adopt or copy it), but not add
    // to it. The adoption writes into the tree of the one who adopts, so it is no exception.
    private boolean isLockedOut(ContainerRequestContext requestContext, DecodedToken token) {
        List<String> segments = pathSegments(requestContext.getUriInfo());
        String method = requestContext.getMethod();
        String subject = token.jwt().getSubject();
        String owner = segments.stream().findFirst().orElse("");
        if (NO_USER_TREE.contains(owner)) {
            // Signing in again (verifications) is what a locked account needs to cancel its deletion.
            return false;
        }
        // The route below the owner, e.g. "GET devices/x/public-keys/0" - one text instead of many tests.
        String route = method + " " + String.join("/", segments.stream().skip(1).toList());
        boolean ownerLocked = !token.isGuest() && accountService.isLocked(new User(new UserId(subject)));
        if (ownerLocked && !(owner.equals(subject) && OPEN_WHILE_LOCKED.matcher(route).matches())) {
            return true;
        }
        // The registration (POST /users) has no owner in its path.
        return !SAFE_METHODS.contains(method) && !owner.isEmpty() && !owner.equals(subject)
            && accountService.isLocked(new User(new UserId(owner)));
    }

    // A guest (ADR 0013 A4) authenticates with a bearer token, a local session with the cookie. The
    // two ways exclude each other: a request with an Authorization header ignores the cookie, and a
    // guest token in the cookie - or a local token as bearer - is no authentication at all.
    private Optional<DecodedToken> authenticate(ContainerRequestContext requestContext) {
        String authorization = requestContext.getHeaderString("Authorization");
        boolean bearer = GuestPolicy.usesBearer(federationSettings.enabled(), authorization);
        Optional<String> value = bearer
            ? GuestPolicy.bearerToken(authorization)
            : ofNullable(requestContext.getCookies().get("token")).map(Cookie::getValue);
        return value
            .flatMap(v -> tokenService.decode(new Token(v)))
            .filter(token -> token.isOfType(TokenType.AUTHENTICATION))
            .filter(token -> token.isGuest() == bearer);
    }

    private static List<String> pathSegments(UriInfo uriInfo) {
        return uriInfo.getPathSegments().stream().map(PathSegment::getPath).toList();
    }

    private User extractUser(UriInfo uriInfo) {
        return uriInfo.getPathSegments()
            .stream()
            .findFirst()
            .map(PathSegment::getPath)
            .map(UserId::new)
            .map(User::new)
            .orElse(null);
    }

    private Optional<DocumentId> extractDocumentId(UriInfo uriInfo) {
        Stream<PathSegment> documentPath = uriInfo.getPathSegments().stream().skip(1);
        return ofNullable(documentPath.iterator())
            .filter(Iterator::hasNext)
            .filter(i -> i.next().getPath().equals("documents"))
            .filter(Iterator::hasNext)
            .map(Iterator::next)
            .map(PathSegment::getPath)
            .map(DocumentId::new);
    }

    private void setupPrincipal(ContainerRequestContext requestContext, Optional<DecodedToken> decodedToken) {
        if (decodedToken.isEmpty()) {
            DefaultSecurityContext context = "anonymous"::toString;
            requestContext.setSecurityContext(context);
            Supplier<Principal> principalSupplier = requestContext.getSecurityContext()::getUserPrincipal;
            request.setAttribute(Principal.class.getName() + ".supplier", principalSupplier);
            return;
        }
        User user = extractUser(requestContext.getUriInfo());
        String principalName = decodedToken.get().jwt().getSubject();
        boolean guest = decodedToken.get().isGuest();
        Function<String, Boolean> isUserInRole = (role) -> hasRole(new User(new UserId(principalName)), user,
            requestContext, guest, role);
        requestContext.setSecurityContext(guest
            ? forGuest(principalName, isUserInRole)
            : forPrincipal(principalName, isUserInRole));
        Supplier<Principal> principalSupplier = requestContext.getSecurityContext()::getUserPrincipal;
        request.setAttribute(Principal.class.getName() + ".supplier", principalSupplier);
    }

    private boolean hasRole(User currentPrincipal, User contextUser, ContainerRequestContext requestContext,
        boolean guest, String role) {
        UriInfo uriInfo = requestContext.getUriInfo();
        if ("owner".equals(role)) {
            return currentPrincipal.equals(contextUser)
                && (!guest || GuestPolicy.allowsOwner(requestContext.getMethod(), pathSegments(uriInfo)));
        }
        if ("authenticated".equals(role)) {
            return true;
        }
        if (!"member".equals(role)) {
            // Only "owner"/"member" are used across the resources (see @RolesAllowed). Deny anything
            // else explicitly rather than let it fall through to the key-chain check - a future
            // @RolesAllowed("admin") or a typo must not be evaluated as a member probe.
            return false;
        }
        return contextUser != null && extractDocumentId(uriInfo)
            .map(documentId -> isMember(contextUser, documentId, currentPrincipal)
                || isProvisionalChatMember(contextUser, documentId, currentPrincipal, uriInfo))
            .orElse(false);
    }

    // ADR 0015 decision 4: the invitee of an ACCEPTED exchange may read and post the chat's messages
    // before the inviter has created the chat document. Restricted to the messages sub-resource and
    // deliberately NOT cached - the exchange can still be declined.
    private boolean isProvisionalChatMember(User owner, DocumentId chatId, User caller, UriInfo uriInfo) {
        List<PathSegment> segments = uriInfo.getPathSegments();
        return segments.size() > MESSAGES_SEGMENT_INDEX
            && segments.get(MESSAGES_SEGMENT_INDEX).getPath().equals("messages")
            && contactService.isProvisionalChatMember(owner, chatId, caller);
    }

    public void clearMembershipCache() {
        membershipCache.clear();
    }

    private boolean isMember(User owner, DocumentId documentId, User member) {
        Boolean cached = membershipCache.get(owner, documentId, member);
        if (cached != null) {
            return cached;
        }
        AccessPath accessPath = (AccessPath) request.getAttribute(AccessPath.class.getName());
        boolean result = documentRepository.verifyAccess(owner, documentId, member, accessPath);
        if (result) {
            membershipCache.put(owner, documentId, member, true);
        }
        return result;
    }
}
