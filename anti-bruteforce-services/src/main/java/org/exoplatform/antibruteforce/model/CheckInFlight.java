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
 * The check of the password of a user that was admitted and whose result is not
 * reported yet.
 *
 * @param userName the user whose password is checked
 * @param expiryTime when the check is dropped if its result is never reported
 * @param reported completed when the result of the check is reported, or when
 *          the check is released
 */
public record CheckInFlight(String userName, Instant expiryTime, CompletableFuture<Void> reported) {
}
