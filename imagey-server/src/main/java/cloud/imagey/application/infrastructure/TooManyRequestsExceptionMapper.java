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

import static jakarta.ws.rs.core.HttpHeaders.RETRY_AFTER;
import static jakarta.ws.rs.core.Response.Status.TOO_MANY_REQUESTS;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cloud.imagey.infrastructure.TooManyRequestsException;

@Provider
@ApplicationScoped
public class TooManyRequestsExceptionMapper implements ExceptionMapper<TooManyRequestsException> {

    private static final Logger LOG = LogManager.getLogger(TooManyRequestsExceptionMapper.class);

    @Override
    public Response toResponse(TooManyRequestsException exception) {
        LOG.info(exception.getMessage());
        return Response.status(TOO_MANY_REQUESTS)
            .header(RETRY_AFTER, Math.max(1, exception.retryAfter().toSeconds()))
            .build();
    }
}
