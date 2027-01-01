package org.snowballmc.snowball.optimizations;

import java.util.Arrays;
import java.util.function.Supplier;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.SwimNodeEvaluator;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.jspecify.annotations.Nullable;

/** One idle synchronous search per thread and immutable evaluator variant. Never cache mob-specific subclasses. */
public enum NodeEvaluatorCache {
    WALK(WalkNodeEvaluator::new),
    FLY(FlyNodeEvaluator::new),
    SWIM(() -> new SwimNodeEvaluator(false)),
    BREACH(() -> new SwimNodeEvaluator(true)),
    AMPHIBIOUS(() -> new AmphibiousNodeEvaluator(false)),
    SHALLOW(() -> new AmphibiousNodeEvaluator(true));

    private final Supplier<NodeEvaluator> factory;
    private final ThreadLocal<Search> idle = new ThreadLocal<>();

    NodeEvaluatorCache(final Supplier<NodeEvaluator> factory) {
        this.factory = factory;
    }

    private static @Nullable NodeEvaluatorCache variant(final NodeEvaluator template) {
        if (template.getClass() == WalkNodeEvaluator.class) return WALK;
        if (template.getClass() == FlyNodeEvaluator.class) return FLY;
        if (template.getClass() == SwimNodeEvaluator.class) return ((SwimNodeEvaluator) template).allowBreaching() ? BREACH : SWIM;
        if (template.getClass() == AmphibiousNodeEvaluator.class) return ((AmphibiousNodeEvaluator) template).prefersShallowSwimming() ? SHALLOW : AMPHIBIOUS;
        return null;
    }

    public static Search acquire(final NodeEvaluator template, final PathNavigationRegion region, final Mob mob) {
        final NodeEvaluatorCache variant = variant(template);
        Search search;
        if (variant == null) {
            search = new Search(null, template);
        } else {
            search = variant.idle.get();
            if (search == null) {
                search = new Search(variant, variant.factory.get());
            } else {
                variant.idle.set(null); // Even prepare/done callbacks can start a nested search.
            }
            search.evaluator.setCanPassDoors(template.canPassDoors());
            search.evaluator.setCanOpenDoors(template.canOpenDoors());
            search.evaluator.setCanFloat(template.canFloat());
            search.evaluator.setCanWalkOverFences(template.canWalkOverFences());
        }
        try {
            search.evaluator.prepare(region, mob);
            search.active = true;
            return search;
        } catch (RuntimeException | Error failure) {
            // Partial prepare cannot safely run done (e.g. amphibious costs may not have been saved).
            search.evaluator.snowballClearPathReferences();
            throw failure;
        }
    }

    public static final class Search implements AutoCloseable {
        private final @Nullable NodeEvaluatorCache variant;
        private boolean active;
        public final NodeEvaluator evaluator;
        public final BinaryHeap openSet = new BinaryHeap();
        public final Node[] neighbors = new Node[32];

        private Search(final @Nullable NodeEvaluatorCache variant, final NodeEvaluator evaluator) {
            this.variant = variant;
            this.evaluator = evaluator;
        }

        @Override
        public void close() {
            if (!this.active) throw new IllegalStateException("Search already released");
            this.active = false;
            try {
                this.evaluator.done();
            } catch (RuntimeException | Error failure) {
                this.evaluator.snowballClearPathReferences();
                throw failure; // Never publish an evaluator whose subclass cleanup failed.
            } finally {
                this.openSet.clear();
                Arrays.fill(this.neighbors, null);
            }
            if (this.variant != null) {
                this.variant.idle.set(this);
            }
        }
    }
}
