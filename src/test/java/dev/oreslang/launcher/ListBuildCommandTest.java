package dev.oreslang.launcher;

/** Test entry for the same handler used by OresMain. */
public final class ListBuildCommandTest {
    public static void main(String[] args) throws Exception {
        System.exit(ListBuildCommand.run(args));
    }
}
