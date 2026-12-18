package io.github.farschidnia.tinydb;

import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/**
 * Merges sorted sources into one sorted stream with one entry per key. The
 * sources are ordered newest first, and when several of them hold the same
 * key, the newest version wins and the older ones are skipped.
 *
 * <p>Deletions are passed through; whoever consumes the stream decides
 * whether to keep them.
 */
final class MergingIterator implements Iterator<Entry> {

    private record Head(Entry entry, int age, Iterator<Entry> source) {
    }

    private static final Comparator<Head> ORDER = Comparator
            .comparing((Head head) -> head.entry().key(), Bytes.ORDER)
            .thenComparingInt(Head::age);

    private final PriorityQueue<Head> heads = new PriorityQueue<>(ORDER);

    MergingIterator(List<Iterator<Entry>> newestFirst) {
        for (int age = 0; age < newestFirst.size(); age++) {
            push(newestFirst.get(age), age);
        }
    }

    @Override
    public boolean hasNext() {
        return !heads.isEmpty();
    }

    @Override
    public Entry next() {
        Head winner = heads.poll();
        if (winner == null) {
            throw new NoSuchElementException();
        }
        push(winner.source(), winner.age());

        while (!heads.isEmpty() && Bytes.compare(heads.peek().entry().key(), winner.entry().key()) == 0) {
            Head shadowed = heads.poll();
            push(shadowed.source(), shadowed.age());
        }
        return winner.entry();
    }

    private void push(Iterator<Entry> source, int age) {
        if (source.hasNext()) {
            heads.add(new Head(source.next(), age, source));
        }
    }
}
