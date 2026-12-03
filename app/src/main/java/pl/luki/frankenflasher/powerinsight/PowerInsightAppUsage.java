/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 *
 * Przeniesione do Franken Flashera z PenguinOS (com.android.internal.os) - zwykla klasa danych w procesie aplikacji
 * zamiast klasy przekazywanej przez Binder.
 */

package pl.luki.frankenflasher.powerinsight;

public class PowerInsightAppUsage implements Cloneable {
    public int uid;
    public String packageName;
    public String appLabel;
    public double consumedPowerMah;
    public long foregroundTimeMs;
    public long backgroundTimeMs;

    public PowerInsightAppUsage() {}

    /** Plytka kopia (pola proste i String) - dla UI, zeby silnik nie zmienial obiektu pokazywanego na ekranie. */
    public PowerInsightAppUsage copy() {
        try {
            return (PowerInsightAppUsage) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }
}
