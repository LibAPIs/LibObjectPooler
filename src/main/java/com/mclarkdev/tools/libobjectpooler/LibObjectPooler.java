package com.mclarkdev.tools.libobjectpooler;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.TimeUnit;

/**
 * LibObjectPooler // LibObjectPooler
 * 
 * A generic object pool capable of managing and expiring old objects.
 * 
 * @param <T> the object type to pool
 * 
 * @author Matthew R. Clark (MClarkDev.com, 2021-2026)
 */
public class LibObjectPooler<T> {

	private final LibObjectPoolerController<T> controller;

	private Timer expireTimer = new Timer();

	private long expireCheckInterval = 15 * 1000;

	private boolean allowCreateNew = true;

	private int maxPoolSize;

	private long timeoutIdle = 0;
	private long maxAge = 0;
	private long maxLockCount = 0;
	private long maxLockTime = 0;

	private int creating;

	// Guard pool membership, locks and reservations with the pool monitor.
	private final Map<T, LibObjectPoolerLock> objectPool = new IdentityHashMap<>();

	/**
	 * Construct a new generic object pool.
	 * 
	 * @param maxPoolSize The initial maximum size of the pool; this can be changed
	 *                    at any time.
	 * @param controller  The controller to use for managing the lifecycle of the
	 *                    pooled objects.
	 */
	public LibObjectPooler(int maxPoolSize, LibObjectPoolerController<T> controller) {

		if (controller == null) {
			throw new IllegalArgumentException("controller cannot be null");
		}

		this.controller = controller;
		this.maxPoolSize = maxPoolSize;

		expireTimer.scheduleAtFixedRate(new TimerTask() {

			@Override
			public void run() {

				destroyExpiredObjects();
			}
		}, expireCheckInterval, expireCheckInterval);
	}

	/**
	 * Borrow immediately, trying the controller at most once.
	 * @throws LibObjectPoolerException if full, shut down or creation fails
	 */
	public T get() throws LibObjectPoolerException {
		return borrow(false, 0);
	}

	/** Wait up to 15 seconds for an object. */
	public T getWait() throws LibObjectPoolerException {
		return getWait(15000);
	}

	/**
	 * Wait for a pooled object, including any creation retries.
	 * A synchronous controller must enforce its own I/O timeout. A result
	 * arriving after the deadline is never handed to the waiting caller.
	 *
	 * @param timeout wait budget in milliseconds
	 * @return a locked object
	 * @throws LibObjectPoolerException on timeout, interruption or shutdown
	 */
	public T getWait(long timeout) throws LibObjectPoolerException {
		if (timeout <= 0) {
			throw new LibObjectPoolerException("failed to get object before timeout");
		}
		return borrow(true, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout));
	}

	private T borrow(boolean wait, long deadline) {
		int failures = 0;
		long retryAt = 0;
		Exception lastFailure = null;
		while (true) {
			synchronized (this) {
				if (!allowCreateNew) {
					throw new LibObjectPoolerException("pool is shut down");
				}
				long now = System.nanoTime();
				long remaining = deadline - now;
				if (wait && remaining <= 0) {
					throw new LibObjectPoolerException("failed to get object before timeout", lastFailure);
				}
				if (wait && Thread.currentThread().isInterrupted()) {
					throw new LibObjectPoolerException("interrupted waiting for object");
				}
				for (Map.Entry<T, LibObjectPoolerLock> entry : objectPool.entrySet()) {
					if (entry.getValue().lock()) {
						return entry.getKey();
					}
				}

				boolean full = objectPool.size() + creating >= maxPoolSize;
				long delay = failures == 0 ? 0 : retryAt - now;
				if (full || delay > 0) {
					if (!wait) {
						throw new LibObjectPoolerException("pool is at max capacity");
					}
					try {
						TimeUnit.NANOSECONDS.timedWait(this, full ? remaining : Math.min(delay, remaining));
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new LibObjectPoolerException("interrupted waiting for object", e);
					}
					continue;
				}
				creating++;
			}

			// The slot is reserved, but a slow factory must not block releases.
			T created;
			try {
				created = controller.onCreate();
				if (created == null) {
					throw new IllegalStateException("controller returned null object");
				}
			} catch (Error e) {
				finishCreation();
				throw e;
			} catch (Exception e) {
				finishCreation();
				if (!wait) {
					throw new LibObjectPoolerException("failed to create object", e);
				}
				lastFailure = e;
				long delay = new LibObjectPoolerBackoffException(++failures, 2.0, e).getBackoffDelay();
				retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay);
				continue;
			}

			synchronized (this) {
				finishCreation();
				if (objectPool.containsKey(created)) {
					throw new LibObjectPoolerException("controller returned an already pooled object");
				}
				if (allowCreateNew && objectPool.size() < maxPoolSize) {
					LibObjectPoolerLock lock = new LibObjectPoolerLock();
					if (wait && (deadline - System.nanoTime() <= 0 || Thread.currentThread().isInterrupted())) {
						// Leave the late result idle for another borrower.
						objectPool.put(created, lock);
						continue;
					}
					lock.lock();
					objectPool.put(created, lock);
					return created;
				}
			}
			dispose(created);
			throw new LibObjectPoolerException("pool shut down or resized during creation");
		}
	}

	private synchronized void finishCreation() {
		creating--;
		notifyAll();
	}

	/**
	 * Get the current size of the object pool.
	 * 
	 * @return The number of objects currently in the pool.
	 */
	public synchronized int getPoolSize() {

		// get the current size of the object pool
		return objectPool.size();
	}

	/**
	 * Get the max size of the object pool.
	 * 
	 * @return The maximum number of objects allowed in the pool.
	 */
	public synchronized int getMaxPoolSize() {

		// get the max size of the object pool
		return maxPoolSize;
	}

	/**
	 * Set the max size of the pool.
	 * 
	 * @param maxPoolSize The maximum number of objects allowed in the pool.
	 */
	public synchronized void setMaxPoolSize(int maxPoolSize) {

		// set the max pool size
		this.maxPoolSize = maxPoolSize;
		notifyAll();
	}

	/**
	 * Release a locked object.
	 * 
	 * @param t The locked object.
	 * @return Returns true if the object was successfully returned to the pool.
	 */
	public boolean release(T t) {

		if (t == null) {
			throw new IllegalArgumentException("cannot release null object");
		}

		synchronized (this) {
			LibObjectPoolerLock lock = objectPool.get(t);
			if (lock == null || !lock.isLocked()) {
				return false;
			}
			lock.unlock();
			notifyAll();
			if (allowCreateNew) {
				return true;
			}
			objectPool.remove(t);
		}
		dispose(t);
		return true;
	}

	/**
	 * Get current number of locked objects.
	 * 
	 * @return The number of objects in the pool that are currently locked.
	 */
	public synchronized int getNumLocked() {

		int locked = 0;
		for (T t : objectPool.keySet()) {

			LibObjectPoolerLock lock = objectPool.get(t);
			if (lock.isLocked()) {

				locked++;
			}
		}

		return locked;
	}

	/**
	 * Get the current max object age.
	 * 
	 * @return The age of the oldest object in the pool.
	 */
	public synchronized long getMaxAge() {

		long oldestLock = 0;

		// loop each object
		for (T t : objectPool.keySet()) {

			// get the lock
			LibObjectPoolerLock lock = objectPool.get(t);

			// calculate age
			long age = (System.currentTimeMillis() - lock.getCreated());

			// check if oldest
			if (age > oldestLock) {

				oldestLock = age;
			}
		}

		// return oldest lock
		return oldestLock;
	}

	/**
	 * Set the maximum allowed age of an object.
	 * 
	 * @param maxAge Expire any objects which are older then the maximum allowable
	 *               age.
	 */
	public synchronized void setMaxAge(long maxAge) {

		this.maxAge = maxAge;
	}

	/**
	 * Get the current max object idle time.
	 * 
	 * @return The maximum idle time of all objects in the pool.
	 */
	public synchronized long getMaxIdle() {

		long oldestIdle = 0;

		// loop each object
		for (T t : objectPool.keySet()) {

			// get the lock
			LibObjectPoolerLock lock = objectPool.get(t);

			// skip if locked
			if (lock.isLocked()) {
				continue;
			}

			// get last lock time
			long locked = lock.getLastLocked();
			if (locked > 0) {

				// calculate idle time
				long idle = (System.currentTimeMillis() - locked);

				// compare to oldest
				if (idle > oldestIdle) {
					oldestIdle = idle;
				}
			}
		}

		// return oldest lock
		return oldestIdle;
	}

	/**
	 * Set the maximum allowed object idle time.
	 * 
	 * @param timeoutIdle Expire any objects which have been idle for longer then
	 *                    the maximum allowed time.
	 */
	public synchronized void setMaxIdleTime(long timeoutIdle) {

		this.timeoutIdle = timeoutIdle;
	}

	/**
	 * Get the object which has been locked the most.
	 * 
	 * @return The number of times the object has been locked.
	 */
	public synchronized long getMaxLockCount() {

		long maxCount = 0;

		// loop each object
		for (T t : objectPool.keySet()) {

			// get the lock
			LibObjectPoolerLock lock = objectPool.get(t);

			// calculate idle time
			long lockCount = lock.getLockCount();

			// check if oldest
			if (lockCount > maxCount) {

				maxCount = lockCount;
			}
		}

		// return oldest lock
		return maxCount;
	}

	/**
	 * Set the maximum number of times an object is allowed to be locked.
	 * 
	 * @param maxLockCount Expire any objects which have been locked more then the
	 *                     maximum allowable amount.
	 */
	public synchronized void setMaxLockCount(long maxLockCount) {

		this.maxLockCount = maxLockCount;
	}

	/**
	 * Set the maximum amount of time an object can remain locked before being
	 * forcibly destroyed.
	 * 
	 * @param maxLockTime Force expire objects which have been locked more then this
	 *                    amount of time.
	 */
	public synchronized void setMaxLockTime(long maxLockTime) {

		this.maxLockTime = maxLockTime;
	}

	/**
	 * Destroys a pooled object, if not locked.
	 * 
	 * @param t The object.
	 * @return Returns true if the object was destroyed from the pool.
	 */
	public boolean destroy(T t) {

		return destroy(t, false);
	}

	/**
	 * Destroy a pooled object, optionally with force.
	 * 
	 * @param t The object.
	 * @return Returns true if the object was destroyed from the pool.
	 */
	public boolean destroy(T t, boolean force) {

		if (t == null) {
			throw new IllegalArgumentException("cannot destroy null object");
		}

		synchronized (this) {
			LibObjectPoolerLock lock = objectPool.get(t);
			if (lock == null || (!force && lock.isLocked())) {
				return false;
			}
			objectPool.remove(t);
			notifyAll();
		}
		dispose(t);
		return true;
	}

	private void dispose(T t) {
		try {
			controller.onDestroy(t);
		} catch (Exception | Error e) {
			throw new IllegalStateException("failed to destroy object", e);
		}
	}

	private synchronized ArrayList<T> snapshot() {
		return new ArrayList<>(objectPool.keySet());
	}

	/** Destroy all idle objects. */
	public int destroyAll() {
		int destroyed = 0;
		for (T t : snapshot()) {
			if (destroy(t)) {
				destroyed++;
			}
		}
		return destroyed;
	}

	/** Stop checkouts. Active objects are disposed when released. */
	public void shutdown() {
		synchronized (this) {
			allowCreateNew = false;
			expireTimer.cancel();
			notifyAll();
		}
		destroyAll();
	}

	/** Check expiry and remove atomically with respect to checkout. */
	public void destroyExpiredObjects() {
		for (T t : snapshot()) {
			synchronized (this) {
				LibObjectPoolerLock lock = objectPool.get(t);
				if (lock == null || !isExpired(lock)) {
					continue;
				}
				objectPool.remove(t);
				notifyAll();
			}
			dispose(t);
		}
	}

	private boolean isExpired(LibObjectPoolerLock lock) {
		long now = System.currentTimeMillis();
		if (lock.isLocked()) {
			return maxLockTime > 0 && now - lock.getLastLocked() > maxLockTime;
		}
		return (timeoutIdle > 0 && now - lock.getLastLocked() > timeoutIdle)
				|| (maxAge > 0 && now - lock.getCreated() > maxAge)
				|| (maxLockCount > 0 && lock.getLockCount() > maxLockCount);
	}
}
