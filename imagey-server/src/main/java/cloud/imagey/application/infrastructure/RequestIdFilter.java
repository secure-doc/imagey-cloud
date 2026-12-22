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
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.ThreadContext;

/**
 * Gives every request a random id that appears in each of its log lines (see {@code log4j2.xml}), so
 * that they can be told apart from those of other requests without logging who sent it. The id is never
 * taken from the request, because a client could use it to forge log lines or to link its requests.
 *
 * <p>Registered by {@link RequestIdFilterRegistration}, as it has to run before all other filters.
 */
public class RequestIdFilter extends HttpFilter {

    /** The key of the id in the log4j {@link ThreadContext}. */
    public static final String REQUEST_ID = "requestId";

    private static final String ATTRIBUTE = RequestIdFilter.class.getName() + "." + REQUEST_ID;
    private static final int ID_LENGTH = 8;

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        // A suspended request (long polling) is resumed on another thread and keeps its id
        if (request.getAttribute(ATTRIBUTE) == null) {
            request.setAttribute(ATTRIBUTE, UUID.randomUUID().toString().substring(0, ID_LENGTH));
        }
        ThreadContext.put(REQUEST_ID, (String) request.getAttribute(ATTRIBUTE));
        try {
            chain.doFilter(request, response);
        } finally {
            ThreadContext.remove(REQUEST_ID);
        }
    }
}
