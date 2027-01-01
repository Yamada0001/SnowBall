package org.bukkit.map;

import java.awt.Color;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/** Optional vector kernel. Keep all incubator references out of MapPalette's class initialization. */
final class VectorMapPalette {
    private static final VectorSpecies<Integer> LANES = IntVector.SPECIES_PREFERRED;

    private VectorMapPalette() {}

    static int convert(int[] argb, byte[] indices) {
        int end = LANES.loopBound(argb.length);
        int[] winners = new int[LANES.length()];
        for (int offset = 0; offset < end; offset += LANES.length()) {
            IntVector pixels = IntVector.fromArray(LANES, argb, offset);
            if (pixels.compare(VectorOperators.GE, 0).allTrue()) continue; // alpha < 128; result is zero-initialized
            IntVector red = pixels.lanewise(VectorOperators.LSHR, 16).and(255);
            IntVector green = pixels.lanewise(VectorOperators.LSHR, 8).and(255);
            IntVector blue = pixels.and(255);
            IntVector best = IntVector.broadcast(LANES, Integer.MAX_VALUE);
            IntVector winner = IntVector.zero(LANES);
            for (int slot = 4; slot < MapPalette.colors.length; ++slot) {
                Color color = MapPalette.colors[slot];
                IntVector sum = red.add(color.getRed());
                IntVector dr = red.sub(color.getRed());
                IntVector dg = green.sub(color.getGreen());
                IntVector db = blue.sub(color.getBlue());
                // Exact Paper weights scaled by 512. The maximum distance fits in a signed int.
                IntVector distance = dr.mul(dr).mul(sum.add(1024))
                    .add(dg.mul(dg).mul(2048)).add(db.mul(db).mul(sum.neg().add(1534)));
                winner = winner.blend(slot, distance.lt(best));
                best = best.min(distance);
            }
            winner.and(pixels.lanewise(VectorOperators.ASHR, 31)).intoArray(winners, 0);
            for (int lane = 0; lane < winners.length; ++lane) indices[offset + lane] = (byte) winners[lane];
        }
        return end;
    }
}
