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
package cloud.imagey.infrastructure.jakartars;

import static jakarta.ws.rs.core.MediaType.APPLICATION_JSON;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Map;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.validation.ValidationException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.Providers;

import cloud.imagey.infrastructure.common.AbstractRecordConverter;

@Provider
@ApplicationScoped
@Consumes(APPLICATION_JSON)
public class RecordMessageBodyReader extends AbstractRecordConverter implements MessageBodyReader<Record> {

    @Context
    private Providers providers;

    @Override
    public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        return type.isRecord();
    }

    @Override
    public Record readFrom(
        Class<Record> type,
        Type genericType,
        Annotation[] annotations,
        MediaType mediaType,
        MultivaluedMap<String, String> httpHeaders,
        InputStream entityStream) throws IOException, WebApplicationException {

        MessageBodyReader<Map> jsonReader = providers.getMessageBodyReader(Map.class, Map.class, annotations, mediaType);
        Map<String, Object> value = readObject(
            () -> jsonReader.readFrom(Map.class, Map.class, annotations, mediaType, httpHeaders, entityStream));
        return type.cast(instantiate(type, value::get));
    }

    // Without the message of the parser: it may quote the body, and this one ends up in the log.
    private static Map<String, Object> readObject(JsonSource source) throws IOException {
        Object value;
        try {
            value = source.read();
        } catch (WebApplicationException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ValidationException("The body is no valid JSON object.");
        }
        if (value == null) {
            throw new ValidationException("The body is no JSON object.");
        }
        return (Map<String, Object>)value;
    }

    private interface JsonSource {
        Object read() throws IOException;
    }
}
