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

import java.util.regex.Pattern;
import java.util.stream.Stream;

import jakarta.validation.ValidationException;

/**
 * Keeps client-supplied values from leading a storage key into the data of another user, e.g. with
 * {@code ../../<userId>/documents/x}. The messages never contain the value: they are logged, and it is
 * unchecked input.
 */
public final class StorageKeys {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    private static final Pattern SEPARATOR = Pattern.compile("[/\\\\]");

    private StorageKeys() {
    }

    /** For ids that the client generates (UUIDs). */
    public static String requireId(String value, String name) {
        if (value == null || !ID.matcher(value).matches()) {
            throw new ValidationException("Invalid " + name);
        }
        return value;
    }

    /** For other values that become exactly one segment of a key, e.g. file names. */
    public static String requireSegment(String value, String name) {
        if (value == null || SEPARATOR.matcher(value).find() || !isHarmless(value)) {
            throw new ValidationException("Invalid " + name);
        }
        return value;
    }

    /** The safety net for whole keys, for values that nobody checked before. */
    public static String requireNoTraversal(String key) {
        if (!Stream.of(SEPARATOR.split(key, -1)).allMatch(StorageKeys::isHarmless)) {
            throw new ValidationException("Invalid storage key");
        }
        return key;
    }

    private static boolean isHarmless(String segment) {
        return !segment.isEmpty() && !segment.equals(".") && !segment.equals("..");
    }
}
