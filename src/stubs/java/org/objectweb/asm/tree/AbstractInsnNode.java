package org.objectweb.asm.tree;

public abstract class AbstractInsnNode {
    public int getOpcode() {
        return -1;
    }

    public AbstractInsnNode getPrevious() {
        return null;
    }

    public AbstractInsnNode getNext() {
        return null;
    }
}
