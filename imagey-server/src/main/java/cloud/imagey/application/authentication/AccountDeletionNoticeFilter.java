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

import java.util.List;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

import cloud.imagey.domain.user.AccountService;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;

/**
 * Marks every read in the tree of an account that is scheduled for deletion with
 * {@code Account-Deletion: <deleteAfter>} (ADR 0024). The clients of the people who chat with it or use
 * its folders learn that way, without asking, that they have to take over what they need.
 */
@Provider
@ApplicationScoped
public class AccountDeletionNoticeFilter implements ContainerResponseFilter {

    public static final String HEADER = "Account-Deletion";

    @Inject
    private AccountService accountService;

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        List<String> segments = request.getUriInfo().getPathSegments().stream().map(PathSegment::getPath).toList();
        String caller = request.getSecurityContext() == null || request.getSecurityContext().getUserPrincipal() == null
            ? "" : request.getSecurityContext().getUserPrincipal().getName();
        String owner = segments.stream().findFirst().orElse("");
        boolean read = List.of("GET", "HEAD").contains(request.getMethod());
        User user = new User(new UserId(owner));
        boolean succeeded = response.getStatusInfo().getFamily() == Response.Status.Family.SUCCESSFUL;
        if (read && succeeded && !caller.isEmpty() && !caller.equals(owner) && accountService.isLocked(user)) {
            accountService.deleteAfter(user)
                .ifPresent(deleteAfter -> response.getHeaders().add(HEADER, deleteAfter.toString()));
        }
    }
}
