// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.actors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.thingsboard.common.util.ThingsBoardThreadFactory;
import org.thingsboard.server.common.msg.TbActorMsg;
import org.thingsboard.server.common.msg.TbActorStopReason;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A paused mailbox holds back normal-priority messages, in order, and keeps processing high-priority ones: a rule node
 * actor relies on this to let messages wait while its start completes asynchronously.
 */
class TbActorMailboxPauseTest {

    private static final String DISPATCHER = "pause-test";
    private static final int RESUME = -1;
    private static final int PAUSE = -2;

    private TbActorSystem actorSystem;
    private ExecutorService executor;
    private final List<Integer> processed = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        actorSystem = new DefaultTbActorSystem(new TbActorSystemSettings(5, 1, 42));
        executor = Executors.newFixedThreadPool(2, ThingsBoardThreadFactory.forName("pause-test"));
        actorSystem.createDispatcher(DISPATCHER, executor);
    }

    @AfterEach
    void tearDown() {
        actorSystem.stop();
        executor.shutdownNow();
    }

    @Test
    void normalPriorityMessagesWaitWhilePausedAndRunInOrderOnResume() {
        TbActorRef actor = createActor(true);
        actor.tell(new IntTbActorMsg(1));
        actor.tell(new IntTbActorMsg(2));
        actor.tellWithHighPriority(new IntTbActorMsg(10)); // e.g. the start's result arriving

        await().atMost(5, TimeUnit.SECONDS).until(() -> processed.contains(10));
        assertThat(processed).containsExactly(10);

        actor.tellWithHighPriority(new IntTbActorMsg(RESUME));
        await().atMost(5, TimeUnit.SECONDS).until(() -> processed.size() == 4);
        assertThat(processed).containsExactly(10, RESUME, 1, 2);
    }

    @Test
    void messagesSentAfterTheResumeFollowTheOnesThatWaited() {
        TbActorRef actor = createActor(true);
        actor.tell(new IntTbActorMsg(1));
        actor.tellWithHighPriority(new IntTbActorMsg(RESUME));
        actor.tell(new IntTbActorMsg(2));

        await().atMost(5, TimeUnit.SECONDS).until(() -> processed.size() == 3);
        assertThat(processed).containsExactly(RESUME, 1, 2);
    }

    @Test
    void pausingWhileProcessingHoldsBackTheRestOfTheQueue() {
        TbActorRef actor = createActor(false);
        actor.tellWithHighPriority(new IntTbActorMsg(PAUSE)); // processed first: the mailbox was not paused
        actor.tell(new IntTbActorMsg(1));
        actor.tell(new IntTbActorMsg(2));

        await().atMost(5, TimeUnit.SECONDS).until(() -> processed.contains(PAUSE));
        await().during(300, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS).until(() -> processed.size() == 1);

        actor.tellWithHighPriority(new IntTbActorMsg(RESUME));
        await().atMost(5, TimeUnit.SECONDS).until(() -> processed.size() == 4);
        assertThat(processed).containsExactly(PAUSE, RESUME, 1, 2);
    }

    @Test
    void resumingAMailboxThatIsNotPausedChangesNothing() {
        TbActorRef actor = createActor(false);
        actor.tellWithHighPriority(new IntTbActorMsg(RESUME));
        actor.tell(new IntTbActorMsg(1));

        await().atMost(5, TimeUnit.SECONDS).until(() -> processed.size() == 2);
        assertThat(processed).containsExactly(RESUME, 1);
    }

    private TbActorRef createActor(boolean pausedOnInit) {
        TbActorId id = new TbStringActorId("pausing-actor");
        return actorSystem.createRootActor(DISPATCHER, new TbActorCreator() {
            @Override
            public TbActorId createActorId() {
                return id;
            }

            @Override
            public TbActor createActor() {
                return new PausingActor(pausedOnInit);
            }
        });
    }

    // Pauses itself in init when asked (as a rule node whose start completes asynchronously), and on PAUSE; resumes on RESUME
    private class PausingActor extends AbstractTbActor {

        private final boolean pausedOnInit;

        PausingActor(boolean pausedOnInit) {
            this.pausedOnInit = pausedOnInit;
        }

        @Override
        public void init(TbActorCtx ctx) throws TbActorException {
            super.init(ctx);
            if (pausedOnInit) {
                ctx.pauseNormalPriority();
            }
        }

        @Override
        public boolean process(TbActorMsg msg) {
            int value = ((IntTbActorMsg) msg).getValue();
            processed.add(value);
            if (value == RESUME) {
                ctx.resumeNormalPriority();
            } else if (value == PAUSE) {
                ctx.pauseNormalPriority();
            }
            return true;
        }

        @Override
        public void destroy(TbActorStopReason stopReason, Throwable cause) {
        }
    }

}
