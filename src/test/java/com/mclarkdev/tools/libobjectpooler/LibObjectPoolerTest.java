package com.mclarkdev.tools.libobjectpooler;

import static org.junit.Assert.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Test;

public class LibObjectPoolerTest {

	private final AtomicInteger destroyed = new AtomicInteger();
	private class Factory implements LibObjectPoolerController<Object> {
		@Override public Object onCreate() { return new Object(); }
		@Override public void onDestroy(Object item) { destroyed.incrementAndGet(); }
	}

	private LibObjectPooler<Object> pool;

	@After
	public void close() {
		pool.shutdown();
	}

	@Test
	public void firstCheckoutIsExclusiveUntilReleased() {
		pool = new LibObjectPooler<>(1, new Factory());
		Object first = pool.getWait();
		assertEquals(1, pool.getNumLocked());
		assertEquals(1, pool.getMaxLockCount());
		assertThrows(LibObjectPoolerException.class, pool::get);
		assertFalse(pool.destroy(first));
		assertTrue(pool.release(first));
		assertFalse(pool.release(first));
		assertSame(first, pool.get());
		assertEquals(2, pool.getMaxLockCount());
		pool.setMaxLockCount(1);
		pool.destroyExpiredObjects();
		assertEquals(0, destroyed.get());
		pool.release(first);
		pool.destroyExpiredObjects();
		assertEquals(1, destroyed.get());
		assertEquals(0, pool.getPoolSize());
	}

	@Test
	public void reservesCapacityDuringCreationAndWakesOnRelease() throws Exception {
		CountDownLatch creating = new CountDownLatch(1);
		CountDownLatch proceed = new CountDownLatch(1);
		pool = new LibObjectPooler<>(1, new Factory() {
			@Override public Object onCreate() {
				creating.countDown();
				try {
					assertTrue(proceed.await(5, TimeUnit.SECONDS));
				} catch (InterruptedException e) {
					throw new AssertionError(e);
				}
				return new Object();
			}
		});
		FutureTask<Object> first = new FutureTask<>(pool::get);
		new Thread(first).start();
		try {
			assertTrue(creating.await(5, TimeUnit.SECONDS));
			assertThrows(LibObjectPoolerException.class, pool::get);
		} finally {
			proceed.countDown();
		}
		Object item = first.get(5, TimeUnit.SECONDS);
		FutureTask<Object> waiter = new FutureTask<>(() -> pool.getWait(10000));
		Thread thread = new Thread(waiter);
		thread.start();
		awaitWaiting(thread);
		assertTrue(pool.release(item));
		assertSame(item, waiter.get(5, TimeUnit.SECONDS));
		pool.release(item);
	}

	private static void awaitWaiting(Thread thread) throws InterruptedException {
		long start = System.nanoTime();
		while (thread.getState() != Thread.State.TIMED_WAITING) {
			assertTrue(thread.isAlive());
			assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
			Thread.sleep(1);
		}
	}

	@Test
	public void backoffNeverStartsARetryOutsideTheBudget() {
		AtomicInteger calls = new AtomicInteger();
		pool = new LibObjectPooler<>(1, new Factory() {
			@Override public Object onCreate() {
				if (calls.incrementAndGet() == 1) {
					throw new IllegalStateException("transient failure");
				}
				return new Object();
			}
		});
		LibObjectPoolerException timeout = assertThrows(LibObjectPoolerException.class, () -> pool.getWait(20));
		assertTrue(timeout.getCause() instanceof IllegalStateException);
		assertEquals(1, calls.get());
		assertEquals(0, pool.getPoolSize());
		assertTrue(pool.release(pool.get()));
	}

	@Test
	public void retriesNullWithinBudget() {
		AtomicInteger calls = new AtomicInteger();
		pool = new LibObjectPooler<>(1, new Factory() {
			@Override public Object onCreate() {
				return calls.incrementAndGet() == 1 ? null : new Object();
			}
		});
		Object item = pool.getWait(5000);
		assertEquals(2, calls.get());
		assertTrue(pool.release(item));
	}

	@Test
	public void aLateResultIsNeverLeasedToTheTimedOutCaller() {
		Object created = new Object();
		pool = new LibObjectPooler<>(1, new Factory() {
			@Override public Object onCreate() {
				try {
					Thread.sleep(40);
				} catch (InterruptedException e) {
					throw new AssertionError(e);
				}
				return created;
			}
		});
		assertThrows(LibObjectPoolerException.class, () -> pool.getWait(10));
		assertEquals(0, pool.getNumLocked());
		assertSame(created, pool.get());
		pool.release(created);
	}

	@Test
	public void interruptionPreservesFlagAndShutdownWakesWaiters() throws Exception {
		pool = new LibObjectPooler<>(1, new Factory());
		Object item = pool.get();
		FutureTask<Boolean> interrupted = new FutureTask<>(() -> {
			assertThrows(LibObjectPoolerException.class, () -> pool.getWait());
			return Thread.currentThread().isInterrupted();
		});
		Thread thread = new Thread(interrupted);
		thread.start();
		awaitWaiting(thread);
		thread.interrupt();
		assertTrue(interrupted.get(5, TimeUnit.SECONDS));

		FutureTask<Void> waiting = new FutureTask<>(() ->
				assertThrows(LibObjectPoolerException.class, () -> pool.getWait()), null);
		thread = new Thread(waiting);
		thread.start();
		awaitWaiting(thread);
		pool.shutdown();
		waiting.get(5, TimeUnit.SECONDS);
		assertTrue(pool.release(item));
		assertEquals(1, destroyed.get());
		assertThrows(LibObjectPoolerException.class, pool::get);
	}

	@Test
	public void duplicateFactoryResultCannotOverwriteAnActiveLease() {
		Object shared = new Object();
		pool = new LibObjectPooler<>(2, new Factory() {
			@Override public Object onCreate() { return shared; }
		});
		assertSame(shared, pool.get());
		assertThrows(LibObjectPoolerException.class, pool::get);
		assertEquals(1, pool.getNumLocked());
		assertTrue(pool.release(shared));
	}
}
