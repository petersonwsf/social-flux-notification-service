package com.socialflux.notification;

import com.socialflux.notification.service.Maintenance;
import com.socialflux.notification.support.AbstractNotificationTest;
import com.socialflux.notification.support.SseClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bloqueio (cópia local de {@code block.*}): apaga as notificações entre os dois nos dois sentidos, suprime as novas (mesmo que
 * o evento que as geraria chegue depois do bloqueio) e libera só as FUTURAS ao desbloquear.
 */
class BlockTest extends AbstractNotificationTest {

    @Autowired
    private Maintenance maintenance;

    @Test
    void blockingRemovesWhatEachOneGeneratedForTheOtherInBothDirections() {
        TestUser ana = newUser();
        TestUser bia = newUser();   // pública: a resposta de conta privada não notifica quem não a segue (D7)
        liked(bia, ana, UUID.randomUUID());                     // ana: LIKE da bia
        follow(bia, ana);                                       // ana: FOLLOW da bia
        replied(bia, ana, UUID.randomUUID(), "oi");             // ana: REPLY da bia
        liked(ana, bia, UUID.randomUUID());                     // bia: LIKE da ana
        followRequested(ana, bia);                              // bia: FOLLOW_REQUEST da ana
        assertThat(notifications(ana)).hasSize(3);
        assertThat(notifications(bia)).hasSize(2);

        block(ana, bia);

        assertThat(notifications(ana)).isEmpty();
        assertThat(notifications(bia)).isEmpty();
        assertThat(unseen(ana)).isZero();
        assertThat(unseen(bia)).isZero();
    }

    @Test
    void aGroupKeepsTheOtherActorsAndOnlyTheBlockedOneLeaves() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        TestUser caio = newUser();
        UUID post = UUID.randomUUID();
        liked(bia, ana, post);
        liked(caio, ana, post);

        block(ana, bia);

        List<Map<String, Object>> list = notifications(ana);
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("totalAtores")).isEqualTo(1);
        assertThat(actorsOf(list.get(0))).extracting(a -> a.get("id")).containsExactly(caio.id.toString());
    }

    @Test
    void theBlockedUserDoesNotNotifyEvenWhenTheTriggeringEventArrivesLater() {
        TestUser ana = newUser();
        TestUser bia = newUser(true);
        block(bia, ana);   // quem bloqueou foi a bia; vale nos dois sentidos

        liked(ana, bia, UUID.randomUUID());
        liked(bia, ana, UUID.randomUUID());
        replied(ana, bia, UUID.randomUUID(), "oi");
        replied(bia, ana, UUID.randomUUID(), "oi");
        follow(ana, bia);
        follow(bia, ana);
        followRequested(ana, bia);
        followRequested(bia, ana);

        assertThat(notifications(ana)).isEmpty();
        assertThat(notifications(bia)).isEmpty();
        // Terceiros continuam notificando normalmente.
        TestUser caio = newUser();
        liked(caio, ana, UUID.randomUUID());
        assertThat(notifications(ana)).hasSize(1);
    }

    @Test
    void unblockingOnlyReleasesFutureNotificationsAndDoesNotBringBackTheOldOnes() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        liked(bia, ana, UUID.randomUUID());
        block(ana, bia);
        assertThat(notifications(ana)).isEmpty();

        unblock(ana, bia);
        assertThat(notifications(ana)).as("as apagadas não voltam").isEmpty();

        liked(bia, ana, UUID.randomUUID());
        assertThat(notifications(ana)).hasSize(1);
    }

    @Test
    void aBlockInTheOtherDirectionKeepsSuppressingAfterTheFirstOneIsUndone() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        block(ana, bia);
        block(bia, ana);
        unblock(ana, bia);

        liked(bia, ana, UUID.randomUUID());
        assertThat(notifications(ana)).isEmpty();

        unblock(bia, ana);
        liked(bia, ana, UUID.randomUUID());
        assertThat(notifications(ana)).hasSize(1);
    }

    @Test
    void theStreamReceivesTheRemovalAndTheNewCount() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        liked(bia, ana, UUID.randomUUID());
        try (SseClient sse = stream(ana, null)) {
            sse.await("contagem");
            String groupId = notifications(ana).get(0).get("id").toString();

            block(ana, bia);

            assertThat(sse.await("removida").json().path("id").asString()).isEqualTo(groupId);
            assertThat(sse.await("contagem", e -> e.json().path("naoVistas").asInt() == 0, Duration.ofSeconds(5))).isNotNull();
        }
    }

    @Test
    void outOfOrderDuplicateAndUnknownEventsAreHandled() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        UUID older = newBlockId();
        UUID newer = newBlockId();

        // removed ANTES do created do mesmo bloqueio: o created atrasado não recria o bloqueio (túmulo)
        events.handleBlock(blockEventJson(UUID.randomUUID(), "block.removed.v1", older, ana.id, bia.id, null));
        events.handleBlock(blockEventJson(UUID.randomUUID(), "block.created.v1", older, ana.id, bia.id, Instant.now()));
        liked(bia, ana, UUID.randomUUID());
        assertThat(notifications(ana)).hasSize(1);

        // um bloqueio mais novo vale e apaga; o created do mais antigo chegando depois não o substitui
        events.handleBlock(blockEventJson(UUID.randomUUID(), "block.created.v1", newer, ana.id, bia.id, Instant.now()));
        UUID oldest = new UUID(older.getMostSignificantBits() - (1L << 16), older.getLeastSignificantBits());
        events.handleBlock(blockEventJson(UUID.randomUUID(), "block.created.v1", oldest, ana.id, bia.id, Instant.now()));
        events.handleBlock(blockEventJson(UUID.randomUUID(), "block.removed.v1", oldest, ana.id, bia.id, null));
        assertThat(notifications(ana)).isEmpty();
        assertThat(jdbc.sql("select block_id from block_edge where blocker_id = :a").param("a", ana.id)
                .query(UUID.class).single()).isEqualTo(newer);

        // mensagem duplicada (mesmo id) e tipo desconhecido: sem efeito nem erro
        String duplicate = blockEventJson(UUID.randomUUID(), "block.removed.v1", newer, ana.id, bia.id, null);
        events.handleBlock(duplicate);
        events.handleBlock(duplicate);
        events.handleBlock(blockEventJson(UUID.randomUUID(), "block.surprise.v1", UUID.randomUUID(), ana.id, bia.id, null));
        liked(bia, ana, UUID.randomUUID());
        assertThat(notifications(ana)).hasSize(1);
    }

    @Test
    void deletingAnAccountRemovesItsBlocksAndOldTombstonesArePruned() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        TestUser carol = newUser();
        block(ana, bia);
        block(carol, ana);
        UUID oldTombstone = UUID.randomUUID();
        jdbc.sql("insert into block_removed (block_id, removed_at) values (:id, now() - interval '8 days')")
                .param("id", oldTombstone).update();

        deleteProfile(ana);

        assertThat(jdbc.sql("select count(*) from block_edge where blocker_id = :id or blocked_id = :id")
                .param("id", ana.id).query(Long.class).single()).isZero();
        assertThat(maintenance.pruneTombstones()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.sql("select count(*) from block_removed where block_id = :id").param("id", oldTombstone)
                .query(Long.class).single()).isZero();
    }
}
