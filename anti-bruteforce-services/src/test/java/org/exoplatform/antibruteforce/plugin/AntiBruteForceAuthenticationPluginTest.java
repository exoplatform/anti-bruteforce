package org.exoplatform.antibruteforce.plugin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentMatcher;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.MockitoJUnitRunner;
import org.slf4j.LoggerFactory;

import org.exoplatform.antibruteforce.utils.Utils;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.container.xml.ValueParam;
import org.exoplatform.services.listener.ListenerService;
import org.exoplatform.services.organization.AccountTemporaryLockedException;
import org.exoplatform.services.organization.OrganizationService;
import org.exoplatform.services.organization.User;
import org.exoplatform.services.organization.UserHandler;
import org.exoplatform.services.organization.UserProfile;
import org.exoplatform.services.organization.UserProfileHandler;

@RunWith(MockitoJUnitRunner.class)
public class AntiBruteForceAuthenticationPluginTest {

  private static final String                ATTEMPTS  = "authenticationAttempts";

  private static final String                LATEST    = "latestAuthFailureTime";

  private static final String                USERNAME  = "user";

  private static final String                RIGHT_PASSWORD = "right";

  private static final String                WRONG_PASSWORD = "wrong";

  private static final Instant               START     = Instant.parse("2026-11-24T10:43:04.000123456Z");

  @Mock
  private OrganizationService                organizationService;

  @Mock
  private ListenerService                    listenerService;

  @Mock
  private UserHandler                        userHandler;

  @Mock
  private UserProfileHandler                 userProfileHandler;

  @Mock
  private User                               user;

  private MutableClock                       clock;

  private ListAppender<ILoggingEvent>        logs;

  private AntiBruteForceAuthenticationPlugin antiBruteForceAuthenticationPlugin;

  @Before
  public void setUp() throws Exception {
    logs = new ListAppender<>();
    logs.start();
    pluginLogger().addAppender(logs);
    clock = new MutableClock(START);
    lenient().when(user.getUserName()).thenReturn(USERNAME);
    lenient().when(organizationService.getUserHandler()).thenReturn(userHandler);
    lenient().when(organizationService.getUserProfileHandler()).thenReturn(userProfileHandler);
    lenient().when(userHandler.findUserByName(USERNAME)).thenReturn(user);
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofSeconds(5));
  }

  @After
  public void removeLogAppender() {
    pluginLogger().detachAppender(logs);
  }

  @Test
  public void doCheck() throws Exception {
    AntiBruteForceAuthenticationPlugin plugin = new AntiBruteForceAuthenticationPlugin(null,
                                                                                       organizationService,
                                                                                       listenerService);
    Map<String, String> attributes = storedProfile();
    attributes.put(ATTEMPTS, "5");
    attributes.put(LATEST, String.valueOf(Instant.now().toEpochMilli()));
    assertThrows(AccountTemporaryLockedException.class, () -> plugin.doCheck(user));

    attributes.put(LATEST, String.valueOf(Instant.now().minus(10, ChronoUnit.MINUTES).toEpochMilli()));
    try {
      plugin.doCheck(user);
    } catch (Exception e) {
      fail("AccountTemporaryLockedException Should not be thrown here");
    }
  }

  @Test
  public void theAccountLockedEmailIsSentByUtils() throws Exception {
    AntiBruteForceAuthenticationPlugin plugin = new AntiBruteForceAuthenticationPlugin(null,
                                                                                       organizationService,
                                                                                       listenerService);
    try (MockedStatic<Utils> utils = mockStatic(Utils.class)) {
      plugin.sendAccountLockedEmail(user);
      utils.verify(() -> Utils.sendAccountLockedEmail(user, Locale.ENGLISH, organizationService), times(1));
    }
  }

  @Test
  public void onCheckFail() throws Exception {
    Map<String, String> attributes = storedProfile();
    attributes.put(ATTEMPTS, "3");
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    assertEquals("4", attributes.get(ATTEMPTS));
    verify(antiBruteForceAuthenticationPlugin, never()).sendAccountLockedEmail(user);

    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    assertEquals("5", attributes.get(ATTEMPTS));
    assertEquals(String.valueOf(START.toEpochMilli()), attributes.get(LATEST));
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
  }

  /**
   * Failures beyond the threshold, recorded while the account is locked, are
   * counted but neither send another email nor move the lock time: they come
   * from requests that passed doCheck before the lock was recorded.
   */
  @Test
  public void onCheckFailWhileLockedSendsNoOtherEmailAndKeepsTheLockTime() throws Exception {
    Map<String, String> attributes = storedProfile();
    for (int i = 0; i < 5; i++) {
      antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    }
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);

    clock.advance(30);
    for (int i = 0; i < 15; i++) {
      antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    }
    assertEquals("20", attributes.get(ATTEMPTS));
    assertEquals(String.valueOf(START.toEpochMilli()), attributes.get(LATEST));
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
  }

  /**
   * Only a successful login resets the count: once a lock has expired, the next
   * failure locks the account again, with a new lock time and a new email.
   */
  @Test
  public void onCheckFailAfterAnExpiredLockLocksAgain() throws Exception {
    Map<String, String> attributes = storedProfile();
    attributes.put(ATTEMPTS, "7");
    attributes.put(LATEST, String.valueOf(START.toEpochMilli()));
    clock.advance(10 * 60L + 1);
    antiBruteForceAuthenticationPlugin.doCheck(user);

    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

    assertEquals("8", attributes.get(ATTEMPTS));
    assertEquals(String.valueOf(clock.instant().toEpochMilli()), attributes.get(LATEST));
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));
  }

  /**
   * A password reset unlocks the account by setting the attempts to 0 in the
   * profile, outside this plugin and without changing the failure time.
   */
  @Test
  public void aResetWrittenInTheProfileUnlocksTheAccount() throws Exception {
    Map<String, String> attributes = storedProfile();
    for (int i = 0; i < 5; i++) {
      antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    }
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));

    attributes.put(ATTEMPTS, "0");

    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    assertEquals("1", attributes.get(ATTEMPTS));
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
  }

  @Test
  public void onCheckFailUnderTheThresholdKeepsCounting() throws Exception {
    Map<String, String> attributes = storedProfile();
    attributes.put(ATTEMPTS, "2");
    attributes.put(LATEST, String.valueOf(START.minus(1, ChronoUnit.DAYS).toEpochMilli()));

    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

    assertEquals("3", attributes.get(ATTEMPTS));
    assertEquals(String.valueOf(START.toEpochMilli()), attributes.get(LATEST));
  }

  /**
   * The profile saved by a failure is committed only when the authenticator
   * ends its request: until then, other requests read the previous value. The
   * state this node recorded keeps the count, the lock and the email right.
   */
  @Test
  public void onCheckFailAndDoCheckUseTheRecordedStateWhileTheProfileIsNotCommitted() throws Exception {
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));

    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));
  }

  @Test
  public void parallelFailuresAreAllCountedAndSendOneEmail() throws Exception {
    UserProfile profile = staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    List<String> savedAttempts = Collections.synchronizedList(new ArrayList<>());
    doAnswer(invocation -> savedAttempts.add(invocation.getArgument(1))).when(profile).setAttribute(eq(ATTEMPTS), anyString());
    int threads = 20;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(executor.submit(() -> {
          start.await();
          antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
          return null;
        }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      executor.shutdownNow();
    }
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
    assertEquals(IntStream.rangeClosed(5, 24).mapToObj(String::valueOf).toList(), savedAttempts);
  }

  /**
   * A successful login resets the count when its request ends: a failure
   * running in parallel, which still reads the attempts of an expired lock,
   * must not lock the account again.
   */
  @Test
  public void aFailureInParallelWithASuccessDoesNotLockAgain() throws Exception {
    staleProfile("5", START.minus(11, ChronoUnit.MINUTES));

    antiBruteForceAuthenticationPlugin.onCheckSuccess(USERNAME);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

    verify(antiBruteForceAuthenticationPlugin, never()).sendAccountLockedEmail(user);
    antiBruteForceAuthenticationPlugin.doCheck(user);
  }

  /**
   * A successful login of a user with no failure records nothing on the node.
   */
  @Test
  public void aSuccessWithoutFailureRecordsNoState() throws Exception {
    staleProfile("0", START.minus(1, ChronoUnit.DAYS));
    antiBruteForceAuthenticationPlugin.onCheckSuccess(USERNAME);

    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
  }

  /**
   * Failures recorded on the node and not committed yet: the profile still has
   * no attempt when the user logs in successfully, and the next failure must
   * count from that success.
   */
  @Test
  public void aSuccessAfterUncommittedFailuresResetsTheCount() throws Exception {
    staleProfile("0", START.minus(1, ChronoUnit.DAYS));
    for (int i = 0; i < 4; i++) {
      antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    }

    antiBruteForceAuthenticationPlugin.onCheckSuccess(USERNAME);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

    verify(antiBruteForceAuthenticationPlugin, never()).sendAccountLockedEmail(user);
    antiBruteForceAuthenticationPlugin.doCheck(user);
  }

  /**
   * The lock recorded by this node keeps the account locked until it ends,
   * then the count starts again from the reset.
   */
  @Test
  public void aProfileWithNoAttemptReadBeforeTheLockKeepsTheAccountLocked() throws Exception {
    Map<String, String> attributes = storedProfile();
    for (int i = 0; i < 5; i++) {
      antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    }
    attributes.put(ATTEMPTS, "0");
    attributes.put(LATEST, String.valueOf(START.minus(1, ChronoUnit.MINUTES).toEpochMilli()));

    clock.advance(10 * 60L - 1);
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));

    clock.advance(1);
    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    assertEquals("1", attributes.get(ATTEMPTS));
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
  }

  @Test
  public void unreadableAttemptsAreReadAsNoFailure() throws Exception {
    Map<String, String> attributes = storedProfile();
    attributes.put(ATTEMPTS, "x");
    attributes.put(LATEST, "y");

    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

    assertEquals("1", attributes.get(ATTEMPTS));
    assertEquals(String.valueOf(START.toEpochMilli()), attributes.get(LATEST));
  }

  /**
   * The states recorded by the node are removed once their lock time is over,
   * at most once a minute.
   */
  @Test
  public void expiredRecordedStatesAreRemovedAtMostOnceAMinute() throws Exception {
    User otherUser = mock(User.class);
    when(otherUser.getUserName()).thenReturn("other");
    when(userHandler.findUserByName("other")).thenReturn(otherUser);
    UserProfile otherProfile = mock(UserProfile.class);
    when(userProfileHandler.findUserProfileByName("other")).thenReturn(otherProfile);
    storedProfile();

    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    assertEquals(1, antiBruteForceAuthenticationPlugin.getRecordedStatesCount());

    // 10:00 after the first failure: its state has expired and is removed
    clock.advance(10 * 60L);
    antiBruteForceAuthenticationPlugin.onCheckFail("other");
    assertEquals(1, antiBruteForceAuthenticationPlugin.getRecordedStatesCount());

    clock.advance(59);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    clock.advance(10 * 60L - 59);
    antiBruteForceAuthenticationPlugin.onCheckFail("other");
    assertEquals(2, antiBruteForceAuthenticationPlugin.getRecordedStatesCount());

    // USERNAME's state expires now, 59 s after the last removal: kept until a
    // minute has passed since that removal
    clock.advance(59);
    antiBruteForceAuthenticationPlugin.onCheckFail("other");
    assertEquals(2, antiBruteForceAuthenticationPlugin.getRecordedStatesCount());

    clock.advance(1);
    antiBruteForceAuthenticationPlugin.onCheckFail("other");
    assertEquals(1, antiBruteForceAuthenticationPlugin.getRecordedStatesCount());
  }

  @Test
  public void onCheckSuccess() throws Exception {
    Map<String, String> attributes = storedProfile();
    for (int i = 0; i < 5; i++) {
      antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    }
    antiBruteForceAuthenticationPlugin.onCheckSuccess(USERNAME);
    assertEquals("0", attributes.get(ATTEMPTS));

    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    assertEquals("1", attributes.get(ATTEMPTS));
    assertTrue(attributes.containsKey(LATEST));
  }

  /**
   * Parallel requests of one user are admitted only up to the attempts left
   * before the lock; then the account is locked with one email, the requests
   * that waited for the checks in flight are refused, and a request with the
   * right password is refused without a check.
   */
  @Test
  public void parallelRequestsOfOneUserAreAdmittedOnlyUpToTheAttemptsLeftBeforeTheLock() throws Exception {
    UserProfile profile = staleProfile("0", START.minus(1, ChronoUnit.DAYS));
    List<String> savedAttempts = Collections.synchronizedList(new ArrayList<>());
    doAnswer(invocation -> savedAttempts.add(invocation.getArgument(1))).when(profile).setAttribute(eq(ATTEMPTS), anyString());
    int requests = 20;
    AtomicInteger passwordChecks = new AtomicInteger();
    CountDownLatch entered = new CountDownLatch(requests);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(requests);
    try {
      List<Future<Boolean>> futures = new ArrayList<>();
      for (int i = 0; i < requests; i++) {
        futures.add(executor.submit(() -> {
          start.await();
          return login(WRONG_PASSWORD, passwordChecks, entered, 100);
        }));
      }
      start.countDown();
      for (Future<Boolean> future : futures) {
        assertFalse(future.get(30, TimeUnit.SECONDS));
      }
    } finally {
      executor.shutdownNow();
    }

    assertEquals(5, passwordChecks.get());
    assertEquals(List.of("1", "2", "3", "4", "5"), savedAttempts);
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
    assertFalse(login(RIGHT_PASSWORD, passwordChecks));
    assertEquals(5, passwordChecks.get());
  }

  /**
   * A request that finds the attempts left taken by a check in flight waits for
   * its report instead of being refused: here the check fails and locks the
   * account, and the request is refused without counting a failure or sending an
   * email. The report wakes the request up: it is decided well before the 5
   * seconds it may wait.
   */
  @Test
  public void aRequestWaitsForTheChecksInFlightAndIsRefusedOnceTheyLockTheAccount() throws Exception {
    Map<String, String> attributes = storedProfile();
    attributes.put(ATTEMPTS, "4");
    attributes.put(LATEST, String.valueOf(START.minus(1, ChronoUnit.MINUTES).toEpochMilli()));
    antiBruteForceAuthenticationPlugin.doCheck(user);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> waiting = executor.submit(() -> {
        antiBruteForceAuthenticationPlugin.doCheck(user);
        return null;
      });
      assertThrows(TimeoutException.class, () -> waiting.get(300, TimeUnit.MILLISECONDS));
      assertEquals("4", attributes.get(ATTEMPTS));
      verify(antiBruteForceAuthenticationPlugin, never()).sendAccountLockedEmail(user);

      antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

      ExecutionException refusal = assertThrows(ExecutionException.class, () -> waiting.get(3, TimeUnit.SECONDS));
      AccountTemporaryLockedException locked = (AccountTemporaryLockedException) refusal.getCause();
      assertEquals(START.truncatedTo(ChronoUnit.MILLIS).plus(10, ChronoUnit.MINUTES), locked.getUnlockTime());
    } finally {
      executor.shutdownNow();
    }
    assertEquals("5", attributes.get(ATTEMPTS));
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
  }

  /**
   * The check in flight succeeds: the request that waited for it is admitted,
   * as if it had come after it.
   */
  @Test
  public void aRequestWaitsForTheChecksInFlightAndIsAdmittedOnceTheySucceed() throws Exception {
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    antiBruteForceAuthenticationPlugin.doCheck(user);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> waiting = executor.submit(() -> {
        antiBruteForceAuthenticationPlugin.doCheck(user);
        return null;
      });
      assertThrows(TimeoutException.class, () -> waiting.get(300, TimeUnit.MILLISECONDS));

      antiBruteForceAuthenticationPlugin.onCheckSuccess(USERNAME);

      assertNull(waiting.get(3, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
  }

  /**
   * A request does not wait for ever for the checks in flight: past the time
   * it may wait, it is refused. It is not a locked account: the refusal is
   * reported and logged with its own reason, and its unlock time ends with the
   * wait, not with the lock.
   */
  @Test
  public void aRequestWaitingTooLongForTheChecksInFlightIsRefusedWithItsOwnReason() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(200));
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    inANewThread(() -> antiBruteForceAuthenticationPlugin.doCheck(user));

    long start = System.nanoTime();
    AccountTemporaryLockedException refusal = assertThrows(AccountTemporaryLockedException.class,
                                                           () -> antiBruteForceAuthenticationPlugin.doCheck(user));

    Duration waited = Duration.ofNanos(System.nanoTime() - start);
    assertTrue(waited.compareTo(Duration.ofMillis(200)) >= 0);
    assertTrue(waited.compareTo(Duration.ofSeconds(3)) < 0);
    assertEquals(START.plusMillis(200), refusal.getUnlockTime());
    verify(listenerService, times(1)).broadcast(eq("login.failed"), isNull(), argThat(failedLoginWithReason("concurrentChecks")));
    verify(listenerService, never()).broadcast(eq("login.failed"), isNull(), argThat(failedLoginWithReason("accountLocked")));
    List<String> warnings = warnings();
    assertTrue(warnings.stream()
                       .anyMatch(warning -> warning.contains("error_msg=\"Login refused: too many logins of the user are being checked\"")));
    assertTrue(warnings.stream().noneMatch(warning -> warning.contains("Account is locked")));
  }

  /**
   * A request that does not get the lock of its user is not decided without
   * it, whatever the time it waited for the lock: it waits until the end of the
   * time it may wait, then is refused, and no check is counted for it.
   */
  @Test
  public void aRequestThatDoesNotGetTheLockOfItsUserIsRefusedNeverAdmitted() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(30));
    storedProfile();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    CountDownLatch release = new CountDownLatch(1);
    Future<?> holder = holdTheLockOfTheUser(executor, release);
    try {

      long start = System.nanoTime();
      AccountTemporaryLockedException refusal = assertThrows(AccountTemporaryLockedException.class,
                                                             () -> antiBruteForceAuthenticationPlugin.doCheck(user));

      Duration waited = Duration.ofNanos(System.nanoTime() - start);
      assertTrue(waited.compareTo(Duration.ofMillis(900)) >= 0);
      assertEquals(START.plusSeconds(1), refusal.getUnlockTime());
      assertEquals(0, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
    } finally {
      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
      executor.shutdownNow();
    }
  }

  /**
   * The time a request may wait covers the wait for the lock of its user: a
   * lock that is held for longer than that does not hold the request for the
   * time the lock may be waited for by the counting of the failures.
   */
  @Test
  public void theWaitForTheLockOfTheUserIsPartOfTheTimeARequestMayWait() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofSeconds(3), Duration.ofMillis(300), Duration.ofSeconds(30));
    storedProfile();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    CountDownLatch release = new CountDownLatch(1);
    Future<?> holder = holdTheLockOfTheUser(executor, release);
    try {

      long start = System.nanoTime();
      assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));

      Duration waited = Duration.ofNanos(System.nanoTime() - start);
      assertTrue(waited.compareTo(Duration.ofMillis(250)) >= 0);
      assertTrue(waited.compareTo(Duration.ofMillis(1500)) < 0);
    } finally {
      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
      executor.shutdownNow();
    }
  }

  /**
   * At most as many requests of a user wait as the attempts before the lock:
   * the next one is refused at once, with no wait, while the others keep
   * waiting and are decided once the check in flight is reported.
   */
  @Test
  public void aRequestBeyondTheWaitingRequestsOfItsUserIsRefusedAtOnce() throws Exception {
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    antiBruteForceAuthenticationPlugin.doCheck(user);
    ExecutorService executor = Executors.newFixedThreadPool(6);
    try {
      List<Future<?>> waiting = new ArrayList<>();
      for (int i = 0; i < 5; i++) {
        waiting.add(executor.submit(() -> {
          antiBruteForceAuthenticationPlugin.doCheck(user);
          return null;
        }));
      }
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (antiBruteForceAuthenticationPlugin.getWaitingRequestsCount() < 5 && System.nanoTime() < until) {
        Thread.sleep(10);
      }
      assertEquals(5, antiBruteForceAuthenticationPlugin.getWaitingRequestsCount());

      Future<?> beyond = executor.submit(() -> {
        antiBruteForceAuthenticationPlugin.doCheck(user);
        return null;
      });
      ExecutionException refusal = assertThrows(ExecutionException.class, () -> beyond.get(2, TimeUnit.SECONDS));
      assertTrue(refusal.getCause() instanceof AccountTemporaryLockedException);
      assertEquals(5, antiBruteForceAuthenticationPlugin.getWaitingRequestsCount());
      for (Future<?> future : waiting) {
        assertFalse(future.isDone());
      }

      antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

      for (Future<?> future : waiting) {
        ExecutionException locked = assertThrows(ExecutionException.class, () -> future.get(3, TimeUnit.SECONDS));
        assertTrue(locked.getCause() instanceof AccountTemporaryLockedException);
      }
      assertEquals(0, antiBruteForceAuthenticationPlugin.getWaitingRequestsCount());
    } finally {
      executor.shutdownNow();
    }
    verify(listenerService, times(1)).broadcast(eq("login.failed"), isNull(), argThat(failedLoginWithReason("concurrentChecks")));
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
  }

  /**
   * One check after the other, each reported before the next request: every
   * check is admitted up to the threshold, and none counts twice.
   */
  @Test
  public void checksOneAfterTheOtherAreAllAdmittedUpToTheThreshold() throws Exception {
    Map<String, String> attributes = storedProfile();
    AtomicInteger passwordChecks = new AtomicInteger();

    for (int i = 0; i < 7; i++) {
      login(WRONG_PASSWORD, passwordChecks);
    }

    assertEquals(5, passwordChecks.get());
    assertEquals("5", attributes.get(ATTEMPTS));
    verify(antiBruteForceAuthenticationPlugin, times(1)).sendAccountLockedEmail(user);
  }

  /**
   * The check in flight of a login that succeeds is released when it is
   * reported: logins that succeed one after the other are never refused, however
   * many they are.
   */
  @Test
  public void successfulLoginsOneAfterTheOtherAreAllAdmitted() throws Exception {
    storedProfile();
    AtomicInteger passwordChecks = new AtomicInteger();

    for (int i = 0; i < 10; i++) {
      assertTrue(login(RIGHT_PASSWORD, passwordChecks));
    }

    assertEquals(10, passwordChecks.get());
  }

  /**
   * A lock that expired leaves the next failure to lock again: one check is
   * admitted, and no other while it is in flight.
   */
  @Test
  public void anExpiredLockAdmitsOneCheckAtATime() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(100));
    staleProfile("7", START.minus(11, ChronoUnit.MINUTES));

    inANewThread(() -> antiBruteForceAuthenticationPlugin.doCheck(user));
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));
  }

  /**
   * A password check can last up to 90 seconds when many people sign in at once:
   * with the plugin's own durations, a check in progress whose result is never
   * reported is kept for 120 seconds.
   */
  @Test
  public void aCheckInProgressIsKeptLongerThanTheLongestPasswordCheck() throws Exception {
    AntiBruteForceAuthenticationPlugin plugin = new AntiBruteForceAuthenticationPlugin(null,
                                                                                       organizationService,
                                                                                       listenerService,
                                                                                       clock);
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));

    inANewThread(() -> plugin.doCheck(user));
    clock.advance(100);
    assertThrows(AccountTemporaryLockedException.class, () -> plugin.doCheck(user));

    clock.advance(21);
    plugin.doCheck(user);
  }

  /**
   * A check in flight whose result is never reported is dropped once its time to
   * live is over, when no later request of its thread releases it.
   */
  @Test
  public void aCheckInFlightNeverReportedIsDroppedAfterItsTimeToLive() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(100));
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));

    inANewThread(() -> antiBruteForceAuthenticationPlugin.doCheck(user));
    clock.advance(29);
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));

    clock.advance(1);
    antiBruteForceAuthenticationPlugin.doCheck(user);
  }

  /**
   * A check whose result is never reported is not released by the next check of
   * its thread: it counts until its time to live is over.
   */
  @Test
  public void aCheckNeverReportedStaysInFlightUntilItsTimeToLiveWhateverTheNextCheckOfItsThread() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(100));
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));

    antiBruteForceAuthenticationPlugin.doCheck(user);
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));
    clock.advance(29);
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));
    assertEquals(1, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());

    clock.advance(1);
    antiBruteForceAuthenticationPlugin.doCheck(user);
  }

  /**
   * The next request of a thread forgets the check the thread left, whose result
   * was never reported. Here that request admits no check of its own, then a
   * success is reported on the thread. That report releases no check: the one
   * left stays in flight until its time to live is over.
   */
  @Test
  public void aCheckLeftByAThreadIsNotReleasedByTheReportOfALaterRequestOfThatThread() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(100));
    UserProfile profile = staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    antiBruteForceAuthenticationPlugin.doCheck(user);
    assertEquals(1, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
    lenient().when(userProfileHandler.findUserProfileByName(USERNAME)).thenThrow(new Exception("unavailable")).thenReturn(profile);

    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckSuccess(USERNAME);

    assertEquals(1, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
  }

  /**
   * A failure releases the check of its thread only when it is for the user of
   * that check: a failure for a user that does not exist leaves the check in
   * flight until its time to live is over.
   */
  @Test
  public void aFailureForAUserThatDoesNotExistReleasesNoCheckOfItsThread() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(100));
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));

    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckFail("unknown");

    assertEquals(1, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));
    clock.advance(30);
    antiBruteForceAuthenticationPlugin.doCheck(user);
  }

  /**
   * A failure for another user leaves the check of its thread in flight until
   * its time to live is over, and counts for the user it is for.
   */
  @Test
  public void aFailureForAnotherUserReleasesNoCheckOfItsThread() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(100));
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    UserProfile otherProfile = anotherUser();

    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckFail("other");

    verify(otherProfile).setAttribute(ATTEMPTS, "1");
    assertEquals(1, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));
    clock.advance(30);
    antiBruteForceAuthenticationPlugin.doCheck(user);
  }

  /**
   * A success releases the check of its thread whatever the user it is for: it
   * frees the attempt the check took, resets the attempts of the user it is for
   * only, and changes no count of the user of the check, whose next failure
   * counts from the attempts it had.
   */
  @Test
  public void aSuccessForAnotherUserReleasesTheCheckOfItsThreadAndChangesNothingOfItsUser() throws Exception {
    Map<String, String> attributes = storedProfile();
    attributes.put(ATTEMPTS, "4");
    attributes.put(LATEST, String.valueOf(START.minus(1, ChronoUnit.MINUTES).toEpochMilli()));
    UserProfile otherProfile = anotherUser();

    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckSuccess("other");

    assertEquals(0, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
    verify(otherProfile).setAttribute(ATTEMPTS, "0");
    verify(userProfileHandler).saveUserProfile(otherProfile, true);
    assertEquals("4", attributes.get(ATTEMPTS));
    assertEquals(String.valueOf(START.minus(1, ChronoUnit.MINUTES).toEpochMilli()), attributes.get(LATEST));
    assertEquals(0, antiBruteForceAuthenticationPlugin.getRecordedStatesCount());
    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    assertEquals("5", attributes.get(ATTEMPTS));
  }

  /**
   * A success for a user that does not exist releases the check of its thread
   * too.
   */
  @Test
  public void aSuccessForAUserThatDoesNotExistReleasesTheCheckOfItsThread() throws Exception {
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));

    antiBruteForceAuthenticationPlugin.doCheck(user);
    antiBruteForceAuthenticationPlugin.onCheckSuccess("unknown");

    assertEquals(0, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
    antiBruteForceAuthenticationPlugin.doCheck(user);
  }

  /**
   * Each report releases the check its own request admitted: the report of a
   * check that outlived its time to live, and was dropped, releases no check
   * that a request admitted since.
   */
  @Test
  public void aReportAfterTheTimeToLiveDoesNotReleaseAYoungerCheck() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(200));
    staleProfile("2", START.minus(1, ChronoUnit.MINUTES));
    ExecutorService firstRequest = Executors.newSingleThreadExecutor();
    try {
      firstRequest.submit(() -> {
        antiBruteForceAuthenticationPlugin.doCheck(user);
        return null;
      }).get(10, TimeUnit.SECONDS);
      clock.advance(30);
      inANewThread(() -> antiBruteForceAuthenticationPlugin.doCheck(user));
      inANewThread(() -> antiBruteForceAuthenticationPlugin.doCheck(user));

      firstRequest.submit(() -> antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME)).get(10, TimeUnit.SECONDS);

      // 3 failures counted and 2 checks in flight: the next one may lock the account
      assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));
    } finally {
      firstRequest.shutdownNow();
    }
  }

  /**
   * A request that waits for a check in flight is decided again when that check
   * expires, without a report to wake it up.
   */
  @Test
  public void aWaitingRequestIsDecidedAgainWhenTheCheckItWaitsForExpires() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Clock.systemUTC(),
                                                   Duration.ofSeconds(5),
                                                   Duration.ofSeconds(5),
                                                   Duration.ofMillis(300));
    staleProfile("4", Instant.now().minus(1, ChronoUnit.MINUTES));
    inANewThread(() -> antiBruteForceAuthenticationPlugin.doCheck(user));
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> waiting = executor.submit(() -> {
        antiBruteForceAuthenticationPlugin.doCheck(user);
        return null;
      });

      assertNull(waiting.get(3, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void theChecksInFlightOfAUserDoNotRefuseAnotherUser() throws Exception {
    antiBruteForceAuthenticationPlugin = newPlugin(Duration.ofMillis(100));
    User otherUser = mock(User.class);
    when(otherUser.getUserName()).thenReturn("other");
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    UserProfile otherProfile = mock(UserProfile.class);
    when(otherProfile.getAttribute(ATTEMPTS)).thenReturn("4");
    when(otherProfile.getAttribute(LATEST)).thenReturn(String.valueOf(START.minus(1, ChronoUnit.MINUTES).toEpochMilli()));
    when(userProfileHandler.findUserProfileByName("other")).thenReturn(otherProfile);

    inANewThread(() -> antiBruteForceAuthenticationPlugin.doCheck(user));
    assertThrows(AccountTemporaryLockedException.class, () -> antiBruteForceAuthenticationPlugin.doCheck(user));

    antiBruteForceAuthenticationPlugin.doCheck(otherUser);
  }

  /**
   * The checks in flight never reported are removed with the expired states,
   * at the same pace.
   */
  @Test
  public void checksInFlightNeverReportedAreRemovedWithTheExpiredStates() throws Exception {
    User otherUser = mock(User.class);
    when(otherUser.getUserName()).thenReturn("other");
    when(userProfileHandler.findUserProfileByName("other")).thenReturn(mock(UserProfile.class));
    storedProfile();

    inANewThread(() -> antiBruteForceAuthenticationPlugin.doCheck(otherUser));
    assertEquals(1, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());

    clock.advance(60);
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);

    assertEquals(0, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
  }

  /**
   * A check admitted for a login that ends with no result, a later security
   * check refusing it, is released when the authenticator ends that check: the
   * request waiting behind it is admitted at once instead of waiting for the
   * time to live of the check, and nothing is counted.
   */
  @Test
  public void aCheckWhoseLoginEndsWithNoResultIsReleasedAndCountsNothing() throws Exception {
    staleProfile("4", START.minus(1, ChronoUnit.MINUTES));
    antiBruteForceAuthenticationPlugin.doCheck(user);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> behind = executor.submit(() -> {
        antiBruteForceAuthenticationPlugin.doCheck(user);
        return null;
      });
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (antiBruteForceAuthenticationPlugin.getWaitingRequestsCount() < 1 && System.nanoTime() < until) {
        Thread.sleep(10);
      }
      assertEquals(1, antiBruteForceAuthenticationPlugin.getWaitingRequestsCount());

      antiBruteForceAuthenticationPlugin.onCheckAborted(USERNAME.toUpperCase(Locale.ROOT));

      behind.get(2, TimeUnit.SECONDS);
      assertEquals(0, antiBruteForceAuthenticationPlugin.getWaitingRequestsCount());
      assertEquals(1, antiBruteForceAuthenticationPlugin.getUsersWithChecksInFlightCount());
    } finally {
      executor.shutdownNow();
    }
    verify(userProfileHandler, never()).saveUserProfile(any(UserProfile.class), eq(true));
    verify(listenerService, never()).broadcast(eq("login.failed"), isNull(), any());
    verify(antiBruteForceAuthenticationPlugin, never()).sendAccountLockedEmail(user);
  }

  private boolean login(String password, AtomicInteger passwordChecks) throws Exception {
    return login(password, passwordChecks, new CountDownLatch(0), 0);
  }

  /**
   * The calls of the authenticator for one login: the lock check, the check of
   * the password, which takes {@code checkMillis} once every request has entered
   * the lock check, then its result. A request that the lock check
   * refuses never reaches the check of its password.
   *
   * @return true when the login succeeds
   */
  private boolean login(String password,
                        AtomicInteger passwordChecks,
                        CountDownLatch entered,
                        long checkMillis) throws Exception {
    entered.countDown();
    try {
      antiBruteForceAuthenticationPlugin.doCheck(user);
    } catch (AccountTemporaryLockedException e) {
      return false;
    }
    assertTrue("a request did not reach the lock check", entered.await(10, TimeUnit.SECONDS));
    Thread.sleep(checkMillis);
    passwordChecks.incrementAndGet();
    if (RIGHT_PASSWORD.equals(password)) {
      antiBruteForceAuthenticationPlugin.onCheckSuccess(USERNAME);
      return true;
    }
    antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME);
    return false;
  }

  private static Logger pluginLogger() {
    return (Logger) LoggerFactory.getLogger(AntiBruteForceAuthenticationPlugin.class);
  }

  private List<String> warnings() {
    return logs.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
  }

  /**
   * Runs the call as another request would, on a thread of its own that ends
   * with it.
   */
  private void inANewThread(Request call) throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      executor.submit(() -> {
        call.run();
        return null;
      }).get(10, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }
  }

  /**
   * Holds the lock of the user's stripe, as a failure does while it saves the
   * profile, until the latch is released.
   */
  private Future<?> holdTheLockOfTheUser(ExecutorService executor, CountDownLatch release) throws Exception {
    CountDownLatch holding = new CountDownLatch(1);
    doAnswer(invocation -> {
      holding.countDown();
      release.await(30, TimeUnit.SECONDS);
      return null;
    }).when(userProfileHandler).saveUserProfile(any(UserProfile.class), eq(true));
    Future<?> failure = executor.submit(() -> antiBruteForceAuthenticationPlugin.onCheckFail(USERNAME));
    assertTrue("the failure did not reach the save of the profile", holding.await(10, TimeUnit.SECONDS));
    return failure;
  }

  /**
   * A second user, named "other", whose profile is returned and kept as is.
   */
  private UserProfile anotherUser() throws Exception {
    User otherUser = mock(User.class);
    when(otherUser.getUserName()).thenReturn("other");
    when(userHandler.findUserByName("other")).thenReturn(otherUser);
    UserProfile otherProfile = mock(UserProfile.class);
    when(userProfileHandler.findUserProfileByName("other")).thenReturn(otherProfile);
    return otherProfile;
  }

  private static ArgumentMatcher<Map<String, String>> failedLoginWithReason(String reason) {
    return info -> USERNAME.equals(info.get("user_id")) && reason.equals(info.get("reason"));
  }

  private AntiBruteForceAuthenticationPlugin newPlugin(Duration checkWaitTimeout) throws Exception {
    return newPlugin(Duration.ofSeconds(5), checkWaitTimeout, Duration.ofSeconds(30));
  }

  private AntiBruteForceAuthenticationPlugin newPlugin(Duration lockTimeout,
                                                       Duration checkWaitTimeout,
                                                       Duration checkInFlightTtl) throws Exception {
    return newPlugin(clock, lockTimeout, checkWaitTimeout, checkInFlightTtl);
  }

  private AntiBruteForceAuthenticationPlugin newPlugin(Clock pluginClock,
                                                       Duration lockTimeout,
                                                       Duration checkWaitTimeout,
                                                       Duration checkInFlightTtl) throws Exception {
    InitParams params = new InitParams();
    params.addParameter(valueParam("maxAuthenticationAttempts", "5"));
    params.addParameter(valueParam("blockingTime", "10"));
    AntiBruteForceAuthenticationPlugin plugin = spy(new AntiBruteForceAuthenticationPlugin(params,
                                                                                           organizationService,
                                                                                           listenerService,
                                                                                           pluginClock,
                                                                                           lockTimeout,
                                                                                           checkWaitTimeout,
                                                                                           checkInFlightTtl));
    lenient().doNothing().when(plugin).sendAccountLockedEmail(user);
    return plugin;
  }

  /**
   * A profile whose attributes are read and written through the returned map,
   * as the committed profile of a single request at a time.
   */
  private Map<String, String> storedProfile() throws Exception {
    Map<String, String> attributes = new ConcurrentHashMap<>();
    UserProfile profile = mock(UserProfile.class);
    lenient().when(profile.getUserName()).thenReturn(USERNAME);
    lenient().when(profile.getAttribute(anyString())).thenAnswer(invocation -> attributes.get(invocation.getArgument(0)));
    lenient().doAnswer(invocation -> attributes.put(invocation.getArgument(0), invocation.getArgument(1)))
             .when(profile)
             .setAttribute(anyString(), anyString());
    lenient().when(userProfileHandler.findUserProfileByName(USERNAME)).thenReturn(profile);
    return attributes;
  }

  /**
   * A profile that keeps returning its committed values whatever is saved: what
   * the other requests read before the failing one ends.
   */
  private UserProfile staleProfile(String attempts, Instant latestFailureTime) throws Exception {
    UserProfile profile = mock(UserProfile.class);
    lenient().when(profile.getUserName()).thenReturn(USERNAME);
    lenient().when(profile.getAttribute(ATTEMPTS)).thenReturn(attempts);
    lenient().when(profile.getAttribute(LATEST)).thenReturn(String.valueOf(latestFailureTime.toEpochMilli()));
    lenient().when(userProfileHandler.findUserProfileByName(USERNAME)).thenReturn(profile);
    return profile;
  }

  private static ValueParam valueParam(String name, String value) {
    ValueParam param = new ValueParam();
    param.setName(name);
    param.setValue(value);
    return param;
  }

  private interface Request {
    void run() throws Exception;
  }

  private static class MutableClock extends Clock {

    private volatile Instant instant;

    MutableClock(Instant instant) {
      this.instant = instant;
    }

    void advance(long seconds) {
      instant = instant.plusSeconds(seconds);
    }

    @Override
    public Instant instant() {
      return instant;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
