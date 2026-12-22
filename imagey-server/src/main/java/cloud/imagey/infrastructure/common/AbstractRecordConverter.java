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
package cloud.imagey.infrastructure.common;

import static org.apache.commons.lang3.ClassUtils.primitiveToWrapper;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import jakarta.json.bind.JsonbBuilder;
import jakarta.validation.ValidationException;

public abstract class AbstractRecordConverter {

    protected Object instantiate(Type type, Object value) {
        if (value instanceof Map) {
            return instantiate(asClass(type), (Map<String, Object>)value);
        } else if (value instanceof List) {
            return instantiate(type, (List<?>)value);
        } else if (value instanceof String) {
            return instantiate(asClass(type), (String)value);
        } else if ((value instanceof String[]) && ((String[])value).length == 1) {
            return instantiate(asClass(type), ((String[])value)[0]);
        } else if (value instanceof Number) {
            return instantiate(asClass(type), (Number)value);
        } else if (value instanceof Boolean) {
            return instantiate(asClass(type), (Boolean)value);
        } else if (value == null) {
            return null;
        } else {
            throw new IllegalArgumentException("Unexpected value: " + value.getClass());
        }
    }

    private static Class<?> asClass(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz;
        }
        throw unexpectedValue();
    }

    private static void requireRecord(Class<?> type) {
        if (!type.isRecord()) {
            throw unexpectedValue();
        }
    }

    // The values come from a request, so one of another type is the client's mistake (400), not ours (500)
    private static ValidationException unexpectedValue() {
        return new ValidationException("A value does not have the expected type.");
    }

    protected Object instantiate(Class<?> type, Map<String, Object> value) {
        requireRecord(type);
        RecordComponent[] recordComponents = type.getRecordComponents();
        if (recordComponents.length == 1 && recordComponents[0].getType().equals(String.class)) {
            return instantiate(type, JsonbBuilder.create().toJson(value));
        } else {
            return instantiate(type, value::get);
        }
    }

    protected Object instantiate(Class<?> type, Function<String, Object> value) {
        RecordComponent[] recordComponents = type.getRecordComponents();
        Class<?>[] parameterTypes = new Class[recordComponents.length];
        Object[] parameters = new Object[recordComponents.length];
        for (int i = 0; i < recordComponents.length; i++) {
            Type parameterType = recordComponents[i].getType();
            parameterTypes[i] = recordComponents[i].getType();
            if (List.class.equals(parameterTypes[i])) {
                parameterType = recordComponents[i].getGenericType();
            }
            parameters[i] = instantiate(parameterType, value.apply(recordComponents[i].getName()));
        }
        return instantiate(type, parameterTypes, parameters);
    }

    protected Object instantiate(Type type, List<?> value) {
        if (!(type instanceof ParameterizedType)) {
            throw unexpectedValue();
        }
        ParameterizedType parameterizedType = (ParameterizedType)type;
        List<Object> list = new ArrayList<>();
        for (Object object: value) {
            list.add(instantiate(parameterizedType.getActualTypeArguments()[0], object));
        }
        return list;
    }

    protected Object instantiate(Class<?> type, Number value) {
        requireRecord(type);
        Class<?> targetType = type.getRecordComponents()[0].getType();
        Class<?> instantiationType = targetType;
        if (targetType.isPrimitive()) {
            instantiationType = primitiveToWrapper(targetType);
        }
        Object convertedValue = instantiate(instantiationType, new Class[] {String.class}, new Object[] {value.toString()});
        return instantiate(type, new Class<?>[] {targetType}, new Object[] {convertedValue});
    }

    protected <T> T instantiate(Class<T> type, String value) {
        if (type.isEnum()) {
            return (T) Enum.valueOf((Class<Enum>) type, value.toUpperCase());
        }
        // A record wrapping another record (e.g. User(Email(String))) is common throughout the
        // domain model and is usually serialized as the innermost plain string (an email address,
        // say). When the target isn't directly constructible from a String, recurse one level in
        // and build the wrapped type first, then wrap it - this mirrors how AbstractRecordMessageBodyWriter
        // unwraps such chains in the other direction when writing.
        if (type.isRecord()) {
            RecordComponent[] recordComponents = type.getRecordComponents();
            if (recordComponents.length == 1 && !recordComponents[0].getType().equals(String.class)) {
                Class<?> innerType = recordComponents[0].getType();
                Object innerValue = instantiate(innerType, value);
                return instantiate(type, new Class<?>[] {innerType}, new Object[] {innerValue});
            }
        }
        return instantiate(type, new Class<?>[] {value.getClass()}, new Object[] {value});
    }

    protected <T> T instantiate(Class<T> type, Boolean value) {
        return instantiate(type, new Class<?>[] {value.getClass()}, new Object[] {value});
    }

    protected <T> T instantiate(Class<T> type, byte[] value) {
        return instantiate(type, new Class<?>[] {value.getClass()}, new Object[] {value});
    }

    protected <T> T instantiate(Class<T> type, Class<?>[] parameterTypes, Object[] parameters) {
        if (parameterTypes.length == 1 && parameterTypes[0] == type) {
            return (T)parameters[0];
        }
        try {
            Constructor<T> constructor = type.getDeclaredConstructor(parameterTypes);
            constructor.setAccessible(true);
            return constructor.newInstance(parameters);
        } catch (InvocationTargetException e) {
            // A record that rejects its value is the client's mistake (400), not ours (500)
            if (e.getCause() instanceof ValidationException invalid) {
                throw invalid;
            }
            if (e.getCause() instanceof IllegalArgumentException) {
                throw unexpectedValue();
            }
            throw new IllegalStateException(e);
        } catch (NoSuchMethodException e) {
            throw unexpectedValue();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
