package dev.marregui.comando.app.lab;

import java.io.IOException;
import java.util.List;
import java.util.function.Supplier;

import dev.marregui.comando.frontear.Frontear;
import dev.marregui.comando.frontear.NativeFrontear;
import dev.marregui.comando.frontear.watch.NodeSnapshot;
import dev.marregui.comando.frontear.watch.Watch;

/**
 * The node this instance hosts now, as {@code node} answers it (null when it hosts none), read through its watch and
 * its snapshot. The drain's thread only: the node it last read is its own.
 */
public final class FrontearSource implements LabSource {

    private final Supplier<Frontear> node;
    private final Supplier<NativeFrontear> nativeNode;
    /** The node the last {@link #since} read, its watch turned on; null before the first. */
    private Object watched;

    public FrontearSource(final Supplier<Frontear> node) {
        this(node, () -> null);
    }

    public FrontearSource(final Supplier<Frontear> node, final Supplier<NativeFrontear> nativeNode) {
        this.node = node;
        this.nativeNode = nativeNode;
    }

    @Override
    public Chunk since(final long after, final int max) {
        final NativeFrontear nativeNow = nativeNode.get();
        if (nativeNow != null) {
            try {
                final boolean restarted = nativeNow != watched;
                final Chunk chunk = NativeObservation.since(nativeNow, restarted ? 0L : after, max, restarted);
                watched = nativeNow;
                return chunk;
            } catch (final IOException _) {
                return new Chunk(List.of(), 0L, after, false);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return new Chunk(List.of(), 0L, after, false);
            }
        }
        final Frontear now = node.get();
        if (now == null) {
            return new Chunk(List.of(), 0L, after, false);
        }
        final boolean restarted = now != watched;
        if (restarted) {
            // the watch stays on once turned on: whoever opened the lab keeps watching this node
            now.watch().on(true);
            watched = now;
        }
        final Watch.Batch batch = now.watch().since(restarted ? 0L : after, max);
        return new Chunk(batch.events(), batch.missed(), batch.last(), restarted);
    }

    @Override
    public NodeSnapshot snapshot() {
        final NativeFrontear nativeNow = nativeNode.get();
        if (nativeNow != null) {
            try {
                return NativeObservation.snapshot(nativeNow);
            } catch (final IOException _) {
                return null;
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        final Frontear now = node.get();
        return now == null ? null : now.snapshot();
    }
}
