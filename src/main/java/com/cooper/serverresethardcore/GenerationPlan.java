package com.cooper.serverresethardcore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Queue;

final class GenerationPlan {
    static final int RADIUS = 8;
    static final int MAX_IN_FLIGHT = 8;

    static boolean shouldStart(long tick, long due, boolean reset, double mspt) {
        return reset || (tick >= due && mspt <= 40);
    }

    static int budget(double mspt, int outstanding) {
        int rate = mspt > 40 ? 0 : mspt >= 25 ? 1 : 2;
        return Math.min(rate, Math.max(0, MAX_IN_FLIGHT - outstanding));
    }

    record Offset(int x, int z) {
        int distanceSquared() { return x * x + z * z; }
    }

    static Queue<Offset> nearestFirst(int radius) {
        var offsets = new ArrayList<Offset>();
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) offsets.add(new Offset(x, z));
        }
        offsets.sort(Comparator.comparingInt(Offset::distanceSquared));
        return new ArrayDeque<>(offsets);
    }
}
