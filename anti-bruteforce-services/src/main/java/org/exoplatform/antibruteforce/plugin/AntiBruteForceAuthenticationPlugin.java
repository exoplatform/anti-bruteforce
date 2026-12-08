/*
 * Copyright (C) 2022 eXo Platform SAS
 *
 *  This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <gnu.org/licenses>.
 */
package org.exoplatform.antibruteforce.plugin;

import org.exoplatform.antibruteforce.model.CheckAdmission;
import org.exoplatform.antibruteforce.model.CheckInFlight;
import org.exoplatform.antibruteforce.model.FailedLogin;
import org.exoplatform.antibruteforce.model.FailedLoginState;
import org.exoplatform.antibruteforce.utils.Utils;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.services.listener.ListenerService;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;
import org.exoplatform.services.organization.AccountTemporaryLockedException;
import org.exoplatform.services.organization.OrganizationService;
import org.exoplatform.services.organization.User;
import org.exoplatform.services.organization.UserProfile;
import org.exoplatform.services.organization.plugin.SecurityCheckAuthenticationPlugin;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Locks an account for {@code blockingTime} minutes once
 * {@code maxAuthenticationAttempts} logins in a row have failed, and sends the
 * user an "account locked" email when the account gets locked. The
 * authentication of a single user can run on several threads at once (a client
 * replaying a stale password on parallel requests), and the profile saved by
 * one of them is committed only when the authenticator ends its request: the
 * failures are therefore counted under a lock shared by the users whose names
 * hash to the same stripe, against the latest of the stored profile and the
 * state this node recorded last. Both are local to the node: on a cluster,
 * failures received at the same time by several nodes can still send one email
 * per node. A password reset ends the lock when it saves the failure time of
 * that lock; one that saves back an older failure time, read from a profile
 * cached before the last recorded failure, is ignored on this node until the
 * lock time of that failure ends: a locked account stays locked, and the
 * failures before the reset still count. A failure that waited too long for its
 * lock is counted without it.
 * <p>
 * The check of a password is not under that lock.
 * {@link #doCheck(User)} admits a check only while the attempts already counted
 * plus the checks in flight would not reach the lock, the checks in flight
 * being those admitted and not yet reported by {@link #onCheckFail(String)} or
 * {@link #onCheckSuccess(String)}. A report releases the check its own request
 * admitted: a success whatever the user it is for, a failure when it is for the
 * user of that check; the three calls run on one thread. A success frees the
 * attempt the check took, and resets only the attempts of the user it is for.
 * Until a check is admitted, the request waits on its own thread
 * for a report or for the expiry of a check in flight, and is decided again:
 * admitted when an attempt is left, refused as locked once the account is
 * locked. The wait of a request, the wait for the lock of the user included,
 * ends after {@code CHECK_WAIT_TIMEOUT_SECONDS}; at most
 * {@code maxAuthenticationAttempts} requests of a user wait at a time, and the
 * following ones are refused at once. A request refused for that reason is not
 * a locked account: it is reported as {@code concurrentChecks}, with an unlock
 * time 5 seconds away. A refused request has its password not checked, counts
 * no failure and sends no email. A check is released by the report of the
 * login that admitted it: a success whatever the user it is for, a failure only
 * when it is for the user of the check. A login that ends with no result
 * reported to this plugin releases its check by
 * {@link #onCheckAborted(String)}, which counts nothing. A check whose result
 * is never reported is released when {@code CHECK_IN_FLIGHT_TTL_SECONDS} are
 * over, then dropped: the next {@code doCheck} of its thread only forgets it,
 * so that no later report of that thread releases it.
 */
public class AntiBruteForceAuthenticationPlugin extends SecurityCheckAuthenticationPlugin {

  private static final Log      LOG                         = ExoLogger.getLogger(AntiBruteForceAuthenticationPlugin.class);

  private static final String     STATUS_NOT_OK               = "ko";

  private static final String     STATUS_OK                   = "ok";

  private static final String     ACCOUNT_LOCKED              = "accountLocked";

  private static final String     WRONG_CREDENTIALS           = "wrongCredentials";

  private static final String     CONCURRENT_CHECKS           = "concurrentChecks";

  private static final String     SERVICE                     = "service";

  private static final String     LOGIN                       = "login";

  private static final String     OPERATION                   = "operation";

  private static final String     STATUS                      = "status";

  private static final String     AUTHENTICATION_ATTEMPTS     = "authenticationAttempts";

  private static final String     LATEST_AUTH_TIME            = "latestAuthFailureTime";

  private static final String     MAX_AUTHENTICATION_ATTEMPTS = "maxAuthenticationAttempts";

  private static final String     BLOCKING_TIME               = "blockingTime";

  private static final String     ACCOUNT_LOCKED_LOG          = SERVICE + "=" + LOGIN + " " + OPERATION + "=" + LOGIN + " "
      + STATUS + "=" + STATUS_NOT_OK
      + " parameters=\"username:{}, authenticationAttempts:{}, maxAuthenticationAttempts:{}, latestAuthFailureTime={}, "
      + "lockTimeInMinutes={}, unlockTime={}\"" + " error_msg=\"Account is locked\"";

  private static final String     CONCURRENT_CHECKS_LOG       = SERVICE + "=" + LOGIN + " " + OPERATION + "=" + LOGIN + " "
      + STATUS + "=" + STATUS_NOT_OK
      + " parameters=\"username:{}, maxAuthenticationAttempts:{}, unlockTime={}\""
      + " error_msg=\"Login refused: too many logins of the user are being checked\"";

  private static final int        USER_LOCK_STRIPES           = 256;

  private static final long       USER_LOCK_TIMEOUT_SECONDS   = 5;

  private static final long       EXPIRED_STATES_SWEEP_SECONDS = 60;

  private static final long       CHECK_IN_FLIGHT_TTL_SECONDS = 30;

  private static final long       CHECK_WAIT_TIMEOUT_SECONDS  = 5;

  private final Lock[]            userLocks                   = new Lock[USER_LOCK_STRIPES];

  private final Map<String, FailedLoginState> recordedStates = new ConcurrentHashMap<>();

  /**
   * By user, the checks in flight, the oldest first. The lists are never
   * modified once stored: they are replaced.
   */
  private final Map<String, List<CheckInFlight>> checksInFlight = new ConcurrentHashMap<>();

  /**
   * By user, the requests waiting for a check in flight. Incremented under the
   * lock of the user's stripe only.
   */
  private final Map<String, Integer> waitingRequests = new ConcurrentHashMap<>();

  /**
   * The check in flight that the current thread admitted in {@code doCheck}:
   * the authenticator checks the password and reports its result on that same
   * thread.
   */
  private final ThreadLocal<CheckInFlight> checkOfThisThread = new ThreadLocal<>();

  private final Clock             clock;

  private final Duration          lockTimeout;

  private final Duration          checkWaitTimeout;

  private final Duration          checkInFlightTtl;

  private final AtomicLong        lastExpiredStatesSweep      = new AtomicLong();

  private int                     maxAuthenticationAttempts   = 5;

  private int                     blockingTime                = 10;

  private OrganizationService     organizationService;

  private ListenerService         listenerService;

  public AntiBruteForceAuthenticationPlugin(InitParams initParams,
                                            OrganizationService organizationService,
                                            ListenerService listenerService) {
    this(initParams, organizationService, listenerService, Clock.systemUTC());
  }

  AntiBruteForceAuthenticationPlugin(InitParams initParams,
                                     OrganizationService organizationService,
                                     ListenerService listenerService,
                                     Clock clock) {
    this(initParams,
         organizationService,
         listenerService,
         clock,
         Duration.ofSeconds(USER_LOCK_TIMEOUT_SECONDS),
         Duration.ofSeconds(CHECK_WAIT_TIMEOUT_SECONDS),
         Duration.ofSeconds(CHECK_IN_FLIGHT_TTL_SECONDS));
  }

  AntiBruteForceAuthenticationPlugin(InitParams initParams,
                                     OrganizationService organizationService,
                                     ListenerService listenerService,
                                     Clock clock,
                                     Duration lockTimeout,
                                     Duration checkWaitTimeout,
                                     Duration checkInFlightTtl) {
    this.organizationService = organizationService;
    this.listenerService = listenerService;
    this.clock = clock;
    this.lockTimeout = lockTimeout;
    this.checkWaitTimeout = checkWaitTimeout;
    this.checkInFlightTtl = checkInFlightTtl;
    for (int i = 0; i < USER_LOCK_STRIPES; i++) {
      userLocks[i] = new ReentrantLock();
    }
    if (initParams != null && initParams.getValueParam(MAX_AUTHENTICATION_ATTEMPTS)!=null) {
      this.maxAuthenticationAttempts=Integer.parseInt(initParams.getValueParam(MAX_AUTHENTICATION_ATTEMPTS).getValue());
    }
    if (initParams != null && initParams.getValueParam(BLOCKING_TIME)!=null) {
      this.blockingTime=Integer.parseInt(initParams.getValueParam(BLOCKING_TIME).getValue());
    }
  }

  @Override
  public void doCheck(User user) throws Exception {
    // A check left by this thread whose result was never reported is forgotten
    // here, so that no later report of this thread releases it: it is released
    // when its time to live is over
    takeCheckOfThisThread();
    try {
      UserProfile profile = organizationService.getUserProfileHandler().findUserProfileByName(user.getUserName());
      CheckAdmission admission = awaitAdmission(user.getUserName(), toState(profile));
      if (admission.admitted() != null) {
        checkOfThisThread.set(admission.admitted());
      } else if (admission.lockedState() != null) {
        FailedLoginState lockedState = admission.lockedState();
        Instant unlockTime = getUnlockTime(lockedState);
        LOG.warn(ACCOUNT_LOCKED_LOG,
                 user.getUserName(),
                 lockedState.attempts(),
                 this.maxAuthenticationAttempts,
                 lockedState.latestFailureTime(),
                 this.blockingTime,
                 unlockTime);
        broadcastFailedLoginEvent(user.getUserName(), STATUS_NOT_OK, ACCOUNT_LOCKED);
        throw new AccountTemporaryLockedException(user.getUserName(), unlockTime);
      } else if (admission.tooManyChecks()) {
        Instant unlockTime = clock.instant().plus(checkWaitTimeout);
        LOG.warn(CONCURRENT_CHECKS_LOG, user.getUserName(), this.maxAuthenticationAttempts, unlockTime);
        broadcastFailedLoginEvent(user.getUserName(), STATUS_NOT_OK, CONCURRENT_CHECKS);
        throw new AccountTemporaryLockedException(user.getUserName(), unlockTime);
      }
    } catch (AccountTemporaryLockedException atle) {
      throw atle;
    } catch (Exception e) {
      LOG.error("Unable to get gatein user profile for user {}", user.getUserName(), e);
    }
  }

  @Override
  public void onCheckFail(String userName) {
    CheckInFlight check = takeCheckOfThisThread();
    String reportedUser = null;
    try {
      User user = organizationService.getUserHandler().findUserByName(userName);
      if (user != null) {
        reportedUser = user.getUserName();
        FailedLogin failure = withUserLock(user.getUserName(), () -> {
          Instant failureTime = clock.instant();
          UserProfile profile = organizationService.getUserProfileHandler().findUserProfileByName(userName);
          if (profile == null) {
            profile = organizationService.getUserProfileHandler().createUserProfileInstance(userName);
          }
          FailedLoginState previous = FailedLoginState.latest(toState(profile), getRecordedState(user.getUserName(), failureTime));
          FailedLoginState next = nextState(previous, failureTime);
          profile.setAttribute(AUTHENTICATION_ATTEMPTS, String.valueOf(next.attempts()));
          profile.setAttribute(LATEST_AUTH_TIME, String.valueOf(next.latestFailureTime().toEpochMilli()));
          organizationService.getUserProfileHandler().saveUserProfile(profile, true);
          recordedStates.put(user.getUserName(), next);
          removeExpiredStates(failureTime);
          return new FailedLogin(failureTime, previous, next);
        });
        Instant now = failure.time();
        FailedLoginState previousState = failure.previousState();
        FailedLoginState newState = failure.newState();

        if (isLocked(previousState, now)) {
          // A request that passed doCheck before the lock was recorded: the
          // account is already locked and its user already notified
          LOG.warn(ACCOUNT_LOCKED_LOG,
                   user.getUserName(),
                   newState.attempts(),
                   this.maxAuthenticationAttempts,
                   newState.latestFailureTime(),
                   this.blockingTime,
                   getUnlockTime(newState));
          broadcastFailedLoginEvent(user.getUserName(), STATUS_NOT_OK, ACCOUNT_LOCKED);
        } else if (newState.attempts() >= this.maxAuthenticationAttempts) {
          LOG.warn(ACCOUNT_LOCKED_LOG,
                   user.getUserName(),
                   newState.attempts(),
                   this.maxAuthenticationAttempts,
                   newState.latestFailureTime(),
                   this.blockingTime,
                   getUnlockTime(newState));
          broadcastFailedLoginEvent(user.getUserName(), STATUS_NOT_OK, ACCOUNT_LOCKED);
          sendAccountLockedEmail(user);
        } else {
          LOG.warn(SERVICE + "=" + LOGIN + " " + OPERATION + "=" + LOGIN + " " + STATUS + "=" + STATUS_NOT_OK
              + " parameters=\"username:{}, authenticationAttempts:{}, latestAuthFailureTime:{}, maxAuthenticationAttempts:{}\""
              + " error_msg=\"Login failed\"", userName, newState.attempts(), now, this.maxAuthenticationAttempts);
          broadcastFailedLoginEvent(user.getUserName(), STATUS_NOT_OK, WRONG_CREDENTIALS);
        }
      }
    } catch (Exception e) {
      LOG.error("Unable to get gatein user profile for user {}", userName, e);
    } finally {
      // Once the failure is recorded: no request is admitted on the attempt
      // this check took before the failure counts. A failure for another user
      // leaves the check in flight
      if (check != null && check.userName().equals(reportedUser)) {
        releaseCheckInFlight(check);
      }
    }
  }

  @Override
  public void onCheckSuccess(String userName) {
    CheckInFlight check = takeCheckOfThisThread();
    try {
      User user = organizationService.getUserHandler().findUserByName(userName);
      if (user != null) {
        withUserLock(user.getUserName(), () -> {
          UserProfile profile = organizationService.getUserProfileHandler().findUserProfileByName(userName);
          if (profile == null) {
            profile = organizationService.getUserProfileHandler().createUserProfileInstance(userName);
          }
          boolean hadFailures = recordedStates.containsKey(user.getUserName()) || toState(profile).attempts() > 0;
          profile.setAttribute(AUTHENTICATION_ATTEMPTS, String.valueOf(0));
          organizationService.getUserProfileHandler().saveUserProfile(profile, true);
          if (hadFailures) {
            // The reset is committed when the request ends: until then, a
            // failure running in parallel must not count from the stored attempts
            recordedStates.put(user.getUserName(), new FailedLoginState(0, clock.instant()));
          }
          return null;
        });
        if (LOG.isDebugEnabled()) {
          LOG.debug(SERVICE + "=" + LOGIN + " " + OPERATION + "=" + LOGIN + " " + STATUS + "=" + STATUS_OK
              + " parameters=\"username:{}, authenticationAttempts:{}, maxAuthenticationAttempts:{}\"",
                    userName,
                    0,
                    this.maxAuthenticationAttempts);
        }
      }
    } catch (Exception e) {
      LOG.error("Unable to get gatein user profile for user {}", userName, e);
    } finally {
      // The request ends: its check frees its attempt whatever the user of the
      // success. Nothing of the user of the check changes
      releaseCheckInFlight(check);
    }
  }

  /**
   * Called by the authenticator, on the thread of {@link #doCheck(User)}, when
   * the login ends with no result reported to this plugin after that check
   * passed. The check this thread admitted is released, whatever the user: the
   * attempt it took is freed and the requests waiting for a report are decided
   * again.
   * Nothing is known of the password, so nothing is counted: no failure, no
   * reset, no email, no event.
   *
   * @param userName the user name given to the login
   */
  public void onCheckAborted(String userName) {
    releaseCheckInFlight(takeCheckOfThisThread());
  }

  void sendAccountLockedEmail(User user) throws Exception {
    Utils.sendAccountLockedEmail(user, Locale.ENGLISH, organizationService);
  }

  int getRecordedStatesCount() {
    return recordedStates.size();
  }

  int getUsersWithChecksInFlightCount() {
    return checksInFlight.size();
  }

  int getWaitingRequestsCount() {
    return waitingRequests.values().stream().mapToInt(Integer::intValue).sum();
  }

  /**
   * Decides on the check of the password of the user, waiting for the report of
   * a check in flight while only the checks in flight refuse it. The lock of the
   * user's stripe is held to decide, never while waiting. The whole decision,
   * the waits for that lock included, takes {@code checkWaitTimeout} at most,
   * and at most {@code maxAuthenticationAttempts} requests of the user wait at a
   * time.
   *
   * @param userName the user to authenticate
   * @param storedState the state read from the profile of the user
   * @return the last decision: a check admitted, now counted as in flight, or
   *         a refusal
   */
  private CheckAdmission awaitAdmission(String userName, FailedLoginState storedState) {
    long deadline = System.nanoTime() + checkWaitTimeout.toNanos();
    boolean waiting = false;
    try {
      while (true) {
        CheckAdmission admission = admitBefore(deadline, userName, storedState, waiting);
        if (!admission.isWaiting()) {
          return admission;
        }
        waiting = true;
        if (!awaitReportOrExpiry(admission, deadline)) {
          return CheckAdmission.refused();
        }
      }
    } finally {
      if (waiting) {
        waitingRequests.computeIfPresent(userName, (name, count) -> count > 1 ? count - 1 : null);
      }
    }
  }

  /**
   * Decides under the lock of the user's stripe, which is waited for until the
   * deadline at most. A decision never runs without that lock: when it is not
   * acquired in time, the request is refused.
   */
  private CheckAdmission admitBefore(long deadline, String userName, FailedLoginState storedState, boolean waiting) {
    Lock userLock = getUserLock(userName);
    boolean locked;
    try {
      locked = userLock.tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      locked = false;
    }
    if (!locked) {
      LOG.warn("Check of the login of user {} refused: the lock was not acquired in {}", userName, checkWaitTimeout);
      return CheckAdmission.refused();
    }
    try {
      return admitCheck(userName, storedState, waiting);
    } finally {
      userLock.unlock();
    }
  }

  /**
   * Admits the check of a password of the user and counts it as in flight until
   * its result is reported, unless the account is locked or the checks already
   * in flight take all the attempts left: if all of them failed, the account
   * would be locked. The request then waits, unless too many requests of the
   * user wait already.
   */
  private CheckAdmission admitCheck(String userName, FailedLoginState storedState, boolean waiting) {
    Instant now = clock.instant();
    // The checks in flight are read before the recorded state: a report records
    // its failure before it releases its check, so a request that no longer sees
    // the check sees the failure
    List<CheckInFlight> inFlight = unexpired(checksInFlight.get(userName), now);
    FailedLoginState state = FailedLoginState.latest(storedState, getRecordedState(userName, now));
    if (isLocked(state, now)) {
      return CheckAdmission.locked(state);
    }
    FailedLoginState ifAllFail = new FailedLoginState(state.attempts() + inFlight.size(), now);
    if (!inFlight.isEmpty() && isLocked(ifAllFail, now)) {
      if (!waiting && waitingRequests.merge(userName, 1, Integer::sum) > this.maxAuthenticationAttempts) {
        waitingRequests.computeIfPresent(userName, (name, count) -> count > 1 ? count - 1 : null);
        return CheckAdmission.refused();
      }
      CompletableFuture<?> anyReport = CompletableFuture.anyOf(inFlight.stream()
                                                                       .map(CheckInFlight::reported)
                                                                       .toArray(CompletableFuture[]::new));
      Instant firstExpiry = inFlight.stream().map(CheckInFlight::expiryTime).min(Comparator.naturalOrder()).orElseThrow();
      return CheckAdmission.waiting(anyReport, firstExpiry);
    }
    CheckInFlight check = new CheckInFlight(userName, now.plus(checkInFlightTtl), new CompletableFuture<>());
    checksInFlight.compute(userName, (name, checks) -> {
      List<CheckInFlight> unexpired = unexpired(checks, now);
      unexpired.add(check);
      return unexpired;
    });
    return CheckAdmission.admitted(check);
  }

  /**
   * Waits until a check in flight is reported or the first of them expires,
   * whichever comes first, and until the deadline at most.
   *
   * @return true when the request has to be decided again, false when the
   *         deadline passed or the thread was interrupted
   */
  private boolean awaitReportOrExpiry(CheckAdmission admission, long deadline) {
    long untilDeadline = deadline - System.nanoTime();
    long untilExpiry = Duration.between(clock.instant(), admission.waitUntil()).toNanos();
    try {
      admission.reportToWaitFor().get(Math.max(0, Math.min(untilDeadline, untilExpiry)), TimeUnit.NANOSECONDS);
      return true;
    } catch (TimeoutException _) {
      return untilExpiry < untilDeadline && untilDeadline > 0;
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    } catch (ExecutionException _) {
      return false;
    }
  }

  private CheckInFlight takeCheckOfThisThread() {
    CheckInFlight check = checkOfThisThread.get();
    checkOfThisThread.remove();
    return check;
  }

  /**
   * Ends a check in flight once the report of its request is recorded: the
   * attempt it took is freed, and the requests waiting for a report are woken
   * up. It frees that attempt only: it changes no count or recorded state of the
   * user of the check. Ending a check twice, or one already dropped when it
   * expired, changes nothing.
   *
   * @param check the check admitted for the request of the reporting thread,
   *          null for none
   */
  private void releaseCheckInFlight(CheckInFlight check) {
    if (check != null) {
      Instant now = clock.instant();
      checksInFlight.computeIfPresent(check.userName(), (name, checks) -> {
        List<CheckInFlight> remaining = unexpired(checks, now);
        remaining.removeIf(inFlight -> inFlight == check);
        return remaining.isEmpty() ? null : remaining;
      });
      check.reported().complete(null);
    }
  }

  private List<CheckInFlight> unexpired(List<CheckInFlight> checks, Instant now) {
    List<CheckInFlight> unexpired = new ArrayList<>();
    if (checks != null) {
      checks.stream().filter(check -> check.expiryTime().isAfter(now)).forEach(unexpired::add);
    }
    return unexpired;
  }

  /**
   * A failure while the account is locked is counted without moving the lock
   * time. The count is reset only by a successful login or a password reset:
   * once a lock has expired, the next failure locks the account again.
   */
  private FailedLoginState nextState(FailedLoginState previousState, Instant now) {
    if (isLocked(previousState, now)) {
      return new FailedLoginState(previousState.attempts() + 1, previousState.latestFailureTime());
    } else {
      return new FailedLoginState(previousState.attempts() + 1, now);
    }
  }

  private boolean isLocked(FailedLoginState state, Instant now) {
    return state.attempts() >= this.maxAuthenticationAttempts && getUnlockTime(state).isAfter(now);
  }

  private Instant getUnlockTime(FailedLoginState state) {
    return state.latestFailureTime().plus(this.blockingTime, ChronoUnit.MINUTES);
  }

  /**
   * @return the state this node recorded for the user, while its lock time
   *         runs: the profile saved with it is committed long before, and from
   *         then on the stored profile alone decides
   */
  private FailedLoginState getRecordedState(String userName, Instant now) {
    FailedLoginState recordedState = recordedStates.get(userName);
    return recordedState == null || getUnlockTime(recordedState).isAfter(now) ? recordedState : null;
  }

  /**
   * A state recorded by this node is only needed until the profile saved with
   * it is committed; once its lock time is over, the profile alone decides.
   */
  private void removeExpiredStates(Instant now) {
    long lastSweep = lastExpiredStatesSweep.get();
    if (now.toEpochMilli() - lastSweep >= EXPIRED_STATES_SWEEP_SECONDS * 1000
        && lastExpiredStatesSweep.compareAndSet(lastSweep, now.toEpochMilli())) {
      recordedStates.values().removeIf(state -> !getUnlockTime(state).isAfter(now));
      checksInFlight.keySet()
                    .forEach(userName -> checksInFlight.computeIfPresent(userName, (name, checks) -> {
                      List<CheckInFlight> unexpired = unexpired(checks, now);
                      return unexpired.isEmpty() ? null : unexpired;
                    }));
    }
  }

  /**
   * Runs the work holding the lock of the user's stripe, released whatever the
   * work does. Waits for that lock for {@code lockTimeout} at most, so that a
   * burst of failures delays the other logins of that stripe by a bounded time.
   * Past it, the work runs without the lock: parallel failures of that user can
   * then lose increments and each send the "account locked" email again. The
   * lock is never held while a password is checked.
   */
  private <T> T withUserLock(String userName, Callable<T> work) throws Exception {
    Lock userLock = getUserLock(userName);
    boolean locked;
    try {
      locked = userLock.tryLock(lockTimeout.toNanos(), TimeUnit.NANOSECONDS);
      if (!locked) {
        LOG.warn("Login attempts of user {} counted without lock: lock not acquired within {}", userName, lockTimeout);
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      LOG.warn("Login attempts of user {} counted without lock: interrupted while waiting for the lock", userName);
      locked = false;
    }
    if (locked) {
      try {
        return work.call();
      } finally {
        userLock.unlock();
      }
    }
    return work.call();
  }

  private Lock getUserLock(String userName) {
    return userLocks[Math.floorMod(userName.hashCode(), USER_LOCK_STRIPES)];
  }

  private FailedLoginState toState(UserProfile profile) {
    if (profile == null) {
      return FailedLoginState.NONE;
    }
    String attempts = profile.getAttribute(AUTHENTICATION_ATTEMPTS);
    String latestFailureTime = profile.getAttribute(LATEST_AUTH_TIME);
    try {
      return new FailedLoginState(attempts == null ? 0 : Integer.parseInt(attempts),
                                  latestFailureTime == null ? Instant.EPOCH
                                                            : Instant.ofEpochMilli(Long.parseLong(latestFailureTime)));
    } catch (NumberFormatException _) {
      // Read as no failure, so that the next login writes valid values again
      LOG.warn("Unreadable login attempts of user {}: {}={}, {}={}",
               profile.getUserName(),
               AUTHENTICATION_ATTEMPTS,
               attempts,
               LATEST_AUTH_TIME,
               latestFailureTime);
      return FailedLoginState.NONE;
    }
  }

  private void broadcastFailedLoginEvent(String userId, String status, String reason) {

    try {
      Map<String, String> info = new HashMap<>();
      info.put("user_id", userId);
      info.put(STATUS, status);
      info.put("reason", reason);

      listenerService.broadcast("login.failed", null, info);
    } catch (Exception e) {
      LOG.error("Error while broadcasting event 'login.failed' for user '{}'", userId, e);
    }
  }
}
