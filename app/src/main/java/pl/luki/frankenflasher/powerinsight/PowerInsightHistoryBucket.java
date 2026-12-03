/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 *
 * Przeniesione do Franken Flashera z PenguinOS (com.android.internal.os) - zwykla klasa danych w procesie aplikacji
 * zamiast klasy przekazywanej przez Binder.
 */

package pl.luki.frankenflasher.powerinsight;

public class PowerInsightHistoryBucket implements Cloneable {
    public int hour;
    public long screenOnMs;
    public int drainPercent;

    public PowerInsightHistoryBucket() {}

    public PowerInsightHistoryBucket(int hour) {
        this.hour = hour;
    }

    /** Plytka kopia (pola proste i String) - dla UI, zeby silnik nie zmienial obiektu pokazywanego na ekranie. */
    public PowerInsightHistoryBucket copy() {
        try {
            return (PowerInsightHistoryBucket) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }
}
