/*
 * Copyright 2026 juren233 (HyperLyrics Enhanced)
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Adapted from HyperLyrics Enhanced online/SearchSourceRaceSelection.kt for HyperGlow CN+.
 * This project is distributed under GPL-3.0; this file retains the original Apache-2.0 notice.
 */
package com.eza.hyperglow.hmc.lyrics;

import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Cross-source race policy, ported from HyperLyrics Enhanced's {@code SearchSourceRaceSelection}
 * (juren233/HyperLyrics-Enhanced, Apache-2.0) and used here under GPL-3.0.
 *
 * Rules: first arrived is taken; a word-timed result replaces a line-timed one regardless of
 * score; within the same kind the higher score replaces; an equal score keeps the first arrival.
 * {@code OnlineLyrics.Found} does not carry a match score (each catalogue already picked its
 * best candidate with {@code LyricMatch}), so the caller supplies the source's order rank.
 */
final class LyricSourceRace<T> {

    private final Predicate<T> wordTimed;
    private final ToIntFunction<T> score;
    private T selected;

    LyricSourceRace(Predicate<T> wordTimed, ToIntFunction<T> score) {
        this.wordTimed = wordTimed;
        this.score = score;
    }

    T selected() {
        return selected;
    }

    /** Returns true when {@code candidate} becomes the new selection. */
    boolean offer(T candidate) {
        if (candidate == null) return false;
        T current = selected;
        boolean better;
        if (current == null) {
            better = true;
        } else if (wordTimed.test(candidate) != wordTimed.test(current)) {
            better = wordTimed.test(candidate);
        } else {
            better = score.applyAsInt(candidate) > score.applyAsInt(current);
        }
        if (better) selected = candidate;
        return better;
    }
}
