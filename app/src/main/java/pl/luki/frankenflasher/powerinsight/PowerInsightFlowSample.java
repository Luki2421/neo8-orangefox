/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 *
 * Przeniesione do Franken Flashera z PenguinOS (com.android.internal.os) - zwykla klasa danych w procesie aplikacji
 * zamiast klasy przekazywanej przez Binder.
 */

package pl.luki.frankenflasher.powerinsight;

public class PowerInsightFlowSample implements Cloneable {
    public long timestamp;
    public int current;
    public boolean isCharging;

    public PowerInsightFlowSample() {}

    public PowerInsightFlowSample(long timestamp, int current, boolean isCharging) {
        this.timestamp = timestamp;
        this.current = current;
        this.isCharging = isCharging;
    }

    /** Plytka kopia (pola proste i String) - dla UI, zeby silnik nie zmienial obiektu pokazywanego na ekranie. */
    public PowerInsightFlowSample copy() {
        try {
            return (PowerInsightFlowSample) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }
}
