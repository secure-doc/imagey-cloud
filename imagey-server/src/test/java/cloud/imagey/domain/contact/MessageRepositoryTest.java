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
package cloud.imagey.domain.contact;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import jakarta.inject.Inject;

import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;

@MonoMeecrowaveConfig
public class MessageRepositoryTest {

    @Inject
    private MessageRepository messageRepository;

    @Test
    @DisplayName("Messages keep the order in which they were stored, also within one millisecond")
    void order() {
        User owner = new User(new UserId("ordering-owner"));
        DocumentId chatId = new DocumentId(UUID.randomUUID().toString());

        List<MessageId> stored = IntStream.range(0, 200)
            .mapToObj(i -> messageRepository.persist(owner, chatId, owner, new MessageContent("message")).id())
            .toList();

        assertThat(messageRepository.fetchMessages(owner, chatId, Optional.empty()))
            .extracting(Message::id).containsExactlyElementsOf(stored);
    }
}
