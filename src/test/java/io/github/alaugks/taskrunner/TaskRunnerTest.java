// SPDX-License-Identifier: Apache-2.0

package io.github.alaugks.taskrunner;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskRunnerTest {

	interface TestTask extends TaskRunnerInterface {}

	interface OtherTask extends TaskRunnerInterface {}

	/** Only tasks of the given interface run, in worker threads named with the "task-" prefix. */
	@Test
	void test_runAll_runsOnlyTasksOfGivenInterfaceInNamedThreads() {
		Set<String> threadNames = ConcurrentHashMap.newKeySet();
		AtomicInteger otherTaskRuns = new AtomicInteger();

		TestTask testTask = () -> threadNames.add(Thread.currentThread().getName());
		OtherTask otherTask = otherTaskRuns::incrementAndGet;

		TaskRunner runner = TaskRunner.builder(List.of(testTask, otherTask)).build();
		runner.runAll(TestTask.class);

		assertThat(threadNames).singleElement().asString().startsWith("task-");
		assertThat(otherTaskRuns.get()).as("Tasks of other interfaces must not run").isZero();
	}

	/** With a sufficient pool size, all tasks run at the same time. */
	@Test
	void test_runAll_runsTasksInParallel() {
		int taskCount = 3;
		CountDownLatch allRunning = new CountDownLatch(taskCount);
		AtomicInteger completed = new AtomicInteger();

		// Each task only finishes once all tasks are running at the same time.
		TestTask task = () -> {
			allRunning.countDown();
			try {
				if (allRunning.await(5, TimeUnit.SECONDS)) {
					completed.incrementAndGet();
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		};

		TaskRunner runner = TaskRunner.builder(List.of(task, task, task))
			.poolSize(taskCount)
			.build();
		runner.runAll(TestTask.class);

		assertThat(completed.get()).as("All tasks should have run at the same time").isEqualTo(taskCount);
	}

	/** With a pool size of 1, never more than one task runs at a time. */
	@Test
	void test_runAll_respectsPoolSize() {
		AtomicInteger running = new AtomicInteger();
		AtomicInteger maxRunning = new AtomicInteger();

		TestTask task = () -> {
			maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
			try {
				new CountDownLatch(1).await(50, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			running.decrementAndGet();
		};

		TaskRunner runner = TaskRunner.builder(List.of(task, task, task))
			.poolSize(1)
			.build();
		runner.runAll(TestTask.class);

		assertThat(maxRunning.get()).isEqualTo(1);
	}

	/** Closing the runner ends its worker threads, so they no longer keep the JVM alive. */
	@Test
	void test_close_stopsWorkerThreads() throws InterruptedException {
		AtomicReference<Thread> worker = new AtomicReference<>();
		TestTask task = () -> worker.set(Thread.currentThread());

		TaskRunner runner = TaskRunner.builder(List.of(task)).build();
		runner.runAll(TestTask.class);
		assertThat(worker.get().isAlive()).as("Worker should stay alive until close").isTrue();

		runner.close();
		assertThat(Thread.currentThread().isInterrupted()).as("Interrupt flag should not be set").isFalse();
		worker.get().join(5_000);

		assertThat(worker.get().isAlive()).as("Worker should have ended after close").isFalse();
	}

	/** close() returns only after running and queued tasks have finished. */
	@Test
	void test_close_waitsForRunningAndQueuedTasks() throws InterruptedException {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger completed = new AtomicInteger();

		TestTask task = () -> {
			started.countDown();
			try {
				release.await();
				completed.incrementAndGet();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		};

		// Pool size 1: the first task runs, the second one stays queued.
		TaskRunner runner = TaskRunner.builder(List.of(task, task)).poolSize(1).build();
		new Thread(() -> runner.runAll(TestTask.class)).start();
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

		Thread closer = new Thread(runner::close);
		closer.start();
		closer.join(200);

		assertThat(closer.isAlive()).as("close should wait for the tasks").isTrue();
		assertThat(completed.get()).isZero();

		release.countDown();
		closer.join(5_000);

		assertThat(closer.isAlive()).as("close should return after the tasks finished").isFalse();
		assertThat(completed.get()).as("Running and queued tasks should have finished").isEqualTo(2);
	}

	/** Interrupting close() interrupts the running tasks and restores the interrupt flag. */
	@Test
	void test_close_interruptsTasksWhenInterrupted() throws InterruptedException {
		CountDownLatch started = new CountDownLatch(1);
		AtomicBoolean taskInterrupted = new AtomicBoolean();
		AtomicBoolean flagRestored = new AtomicBoolean();

		TestTask task = () -> {
			started.countDown();
			try {
				new CountDownLatch(1).await();
			} catch (InterruptedException e) {
				taskInterrupted.set(true);
				Thread.currentThread().interrupt();
			}
		};

		TaskRunner runner = TaskRunner.builder(List.of(task)).build();
		new Thread(() -> runner.runAll(TestTask.class)).start();
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

		Thread closer = new Thread(() -> {
			runner.close();
			flagRestored.set(Thread.currentThread().isInterrupted());
		});
		closer.start();
		closer.interrupt();
		closer.join(5_000);

		assertThat(closer.isAlive()).as("close should return after the interrupt").isFalse();
		assertThat(taskInterrupted.get()).as("Running task should be interrupted").isTrue();
		assertThat(flagRestored.get()).as("Interrupt flag should be restored").isTrue();
	}

	/** An interrupted caller gets the interrupt flag restored and a TaskRunnerRuntimeException. */
	@Test
	void test_runAll_restoresInterruptFlagWhenInterrupted() {
		CountDownLatch release = new CountDownLatch(1);
		TestTask blockingTask = () -> {
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		};

		TaskRunner runner = TaskRunner.builder(List.of(blockingTask)).build();

		Thread.currentThread().interrupt();
		try {
			assertThatThrownBy(() -> runner.runAll(TestTask.class))
				.isInstanceOf(TaskRunnerRuntimeException.class)
				.hasCauseInstanceOf(InterruptedException.class);

			assertThat(Thread.currentThread().isInterrupted()).as("Interrupt flag should be restored").isTrue();
		} finally {
			Thread.interrupted();
			release.countDown();
		}
	}

	/** An exception thrown by a task is wrapped in a TaskRunnerRuntimeException. */
	@Test
	void test_runAll_wrapsExceptionOfTask() {
		TestTask failingTask = () -> { throw new IllegalStateException("Boom"); };

		TaskRunner runner = TaskRunner.builder(List.of(failingTask)).build();

		assertThatThrownBy(() -> runner.runAll(TestTask.class))
			.isInstanceOf(TaskRunnerRuntimeException.class)
			.hasCauseInstanceOf(IllegalStateException.class)
			.cause().hasMessage("Boom");
	}

	/** Running tasks on a closed runner fails with a TaskRunnerRuntimeException. */
	@Test
	void test_runAll_afterCloseThrowsTaskRunnerRuntimeException() {
		TestTask task = () -> { };

		TaskRunner runner = TaskRunner.builder(List.of(task)).build();
		runner.close();

		assertThatThrownBy(() -> runner.runAll(TestTask.class))
			.isInstanceOf(TaskRunnerRuntimeException.class)
			.hasCauseInstanceOf(RejectedExecutionException.class);
	}

	/** The builder rejects a pool size below 1 and a null task list. */
	@Test
	void test_builder_rejectsInvalidArguments() {
		TaskRunner.Builder builder = TaskRunner.builder(List.of());

		assertThatThrownBy(() -> builder.poolSize(0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> TaskRunner.builder(null)).isInstanceOf(NullPointerException.class);
	}
}
