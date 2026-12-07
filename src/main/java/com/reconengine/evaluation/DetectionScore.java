package com.reconengine.evaluation;

import com.reconengine.model.Break;
import com.reconengine.model.BreakType;

import java.util.*;
import java.util.stream.Collectors;

public record DetectionScore(int truePositives, int falseNegatives, int falsePositives) {
    public double recall() {
        int denom = truePositives + falseNegatives;
        return denom == 0 ? 1.0 : (double) truePositives / denom;
    }

    public double precision() {
        int denom = truePositives + falsePositives;
        return denom == 0 ? 1.0 : (double) truePositives / denom;
    }

    public static DetectionScore tradeLevel(Set<String> truthIds, Collection<Break> breaks) {
        Set<String> detected = breaks.stream().map(Break::tradeId).collect(Collectors.toSet());
        int tp = (int) truthIds.stream().filter(detected::contains).count();
        int fn = truthIds.size() - tp;
        int fp = (int) detected.stream().filter(id -> !truthIds.contains(id)).count();
        return new DetectionScore(tp, fn, fp);
    }

    public static DetectionScore typeLevel(Map<String, List<BreakType>> truth, Collection<Break> breaks) {
        Set<String> truthPairs = new HashSet<>();
        truth.forEach((id, types) -> types.forEach(t -> truthPairs.add(id + "|" + t)));
        Set<String> detectedPairs = breaks.stream()
                .map(b -> b.tradeId() + "|" + b.breakType())
                .collect(Collectors.toSet());
        int tp = (int) truthPairs.stream().filter(detectedPairs::contains).count();
        int fn = truthPairs.size() - tp;
        int fp = (int) detectedPairs.stream().filter(p -> !truthPairs.contains(p)).count();
        return new DetectionScore(tp, fn, fp);
    }

    public String format() {
        return "TP=%d FN=%d FP=%d  recall=%.1f%% precision=%.1f%%"
                .formatted(truePositives, falseNegatives, falsePositives, 100 * recall(), 100 * precision());
    }
}
