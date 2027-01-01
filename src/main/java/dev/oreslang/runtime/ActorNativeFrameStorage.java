package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Keeps an actor's suspended frames in that actor's private 32-bit heap.
 *
 * <p>The heap never issues an offset twice, so a freed frame block goes back to
 * a free list by size and is used again. A long-lived actor therefore stops
 * taking heap bytes once it has seen its largest number of paused frames.
 *
 * <p>{@link ActorFrameArena} calls this class under its own lock. Blocks are
 * taken, read and written only on the actor's turn, and the heap checks that.
 * A cancelled frame can be freed outside a turn, so freeing never touches heap
 * memory: a block is zeroed when it is handed out again. The heap's own close
 * frees every page.
 */
final class ActorNativeFrameStorage implements ActorFrameArena.Storage {
    private static final int MIN_BLOCK_BYTES = 64;
    private static final int FIRST_PAGE_BYTES = 256;
    private static final int MAX_PAGE_BYTES = 4096;
    private static final int SIZE_CLASSES = 32;

    private final Supplier<ActorNativeArena> currentHeap;
    private final List<ArrayDeque<HeapBlock>> free = new ArrayList<>(SIZE_CLASSES);
    private ActorNativeArena heap;
    private int nextPageBytes;

    ActorNativeFrameStorage(Supplier<ActorNativeArena> currentHeap) {
        this.currentHeap = Objects.requireNonNull(currentHeap, "currentHeap");
        for (int i = 0; i < SIZE_CLASSES; i++) free.add(new ArrayDeque<>());
    }

    @Override public ActorFrameArena.Block allocate(int size) {
        if (size <= 0 || size > (1 << 30)) throw new IllegalArgumentException("invalid frame size");
        ActorNativeArena now = Objects.requireNonNull(currentHeap.get(), "actor heap");
        if (now != heap) {
            // A hot upgrade replaced the heap. The old one frees its own pages.
            for (ArrayDeque<HeapBlock> blocks : free) blocks.clear();
            heap = now;
            nextPageBytes = FIRST_PAGE_BYTES;
        }
        int wanted = sizeClass(size);
        HeapBlock block = takeFree(wanted);
        if (block == null) {
            addPage(1 << wanted);
            block = takeFree(wanted);
        }
        try {
            block.region.writeBytes(block.offset, new byte[size]);
        } catch (RuntimeException | Error failure) {
            free.get(block.sizeClass).addFirst(block);
            throw failure;
        }
        block.size = size;
        return block;
    }

    private HeapBlock takeFree(int wanted) {
        for (int i = wanted; i < SIZE_CLASSES; i++) {
            HeapBlock block = free.get(i).pollFirst();
            if (block != null) return block;
        }
        return null;
    }

    private void addPage(int needed) {
        int bytes = Math.max(needed, nextPageBytes);
        ActorNativeArena.Region page;
        try {
            page = region(bytes);
        } catch (IllegalStateException full) {
            if (bytes == needed) throw full;
            bytes = needed;
            page = region(bytes);
        }
        nextPageBytes = Math.min(MAX_PAGE_BYTES, nextPageBytes * 2);
        // The requested block comes first; the rest becomes the largest blocks that fit.
        int offset = 0;
        int part = needed;
        while (offset < bytes) {
            int sizeClass = Integer.numberOfTrailingZeros(part);
            free.get(sizeClass).addLast(new HeapBlock(heap, page, offset, sizeClass));
            offset += part;
            part = Integer.highestOneBit(bytes - offset);
        }
    }

    private ActorNativeArena.Region region(int bytes) {
        try {
            return heap.region(bytes);
        } catch (IllegalArgumentException full) {
            throw new IllegalStateException("actor heap has no room for a suspended frame", full);
        }
    }

    private static int sizeClass(int size) {
        int rounded = Math.max(MIN_BLOCK_BYTES, size);
        return Integer.SIZE - Integer.numberOfLeadingZeros(rounded - 1);
    }

    private final class HeapBlock implements ActorFrameArena.Block {
        private final ActorNativeArena owner;
        private final ActorNativeArena.Region region;
        private final int offset;
        private final int sizeClass;
        private int size;

        HeapBlock(ActorNativeArena owner, ActorNativeArena.Region region, int offset, int sizeClass) {
            this.owner = owner;
            this.region = region;
            this.offset = offset;
            this.sizeClass = sizeClass;
        }

        @Override public int size() { return size; }

        @Override public void write(int at, byte[] source) {
            Objects.checkFromIndexSize(at, source.length, size);
            region.writeBytes(offset + at, source);
        }

        @Override public byte[] read(int at, int length) {
            Objects.checkFromIndexSize(at, length, size);
            byte[] copy = new byte[length];
            region.readBytes(offset + at, copy);
            return copy;
        }

        @Override public void free() {
            if (owner == heap) free.get(sizeClass).addFirst(this);
        }
    }
}
