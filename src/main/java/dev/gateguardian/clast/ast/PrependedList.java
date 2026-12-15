// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;

/** Read-only O(1) view prepending a node's {@code arrayFiller} ahead of its immutable {@code inner} list. */
final class PrependedList extends AbstractList<AstNode> implements RandomAccess {
    private final AstNode head;
    private final List<AstNode> tail;

    PrependedList(AstNode head, List<AstNode> tail) {
        this.head = head;
        this.tail = tail;
    }

    @Override
    public AstNode get(int index) {
        return index == 0 ? head : tail.get(index - 1);
    }

    @Override
    public int size() {
        return tail.size() + 1;
    }
}
