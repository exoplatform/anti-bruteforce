/*
 * Copyright (C) 2026 eXo Platform SAS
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
package org.exoplatform.antibruteforce.model;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;

/**
 * The decision on the check of the password of a user: admitted, refused
 * because the account is locked, refused because of the checks in progress, or
 * pending on a report of those checks.
 *
 * @param admitted the check in flight that was counted for the request, or null
 *          when the check is not admitted
 * @param lockedState the state of the locked account that refuses the check, or
 *          null
 * @param tooManyChecks true when the request is refused without the account
 *          being locked: too many requests of the user wait already, or the
 *          decision could not be taken in time
 * @param reportToWaitFor when the checks in flight alone refuse the check for
 *          now, completed when one of them is reported; null otherwise
 * @param waitUntil when the first of those checks expires, after which the
 *          decision can change; null when there is no report to wait for
 */
public record CheckAdmission(CheckInFlight admitted,
                             FailedLoginState lockedState,
                             boolean tooManyChecks,
                             CompletableFuture<?> reportToWaitFor,
                             Instant waitUntil) {

  public static CheckAdmission admitted(CheckInFlight check) {
    return new CheckAdmission(check, null, false, null, null);
  }

  public static CheckAdmission locked(FailedLoginState state) {
    return new CheckAdmission(null, state, false, null, null);
  }

  public static CheckAdmission refused() {
    return new CheckAdmission(null, null, true, null, null);
  }

  public static CheckAdmission waiting(CompletableFuture<?> reportToWaitFor, Instant waitUntil) {
    return new CheckAdmission(null, null, false, reportToWaitFor, waitUntil);
  }

  public boolean isWaiting() {
    return reportToWaitFor != null;
  }

}
