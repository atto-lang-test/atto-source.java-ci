package dev.oreslang.runtime.deploy;

/**
 * A target whose actors can start on a promoted version. So it can be kept
 * across a restart ({@link AttoDeployEndpointV1#keepPromoted}).
 */
public interface AttoRestartDeployTargetV1 extends AttoDeployTargetV1 {
    /** Makes a loaded image the version that the first member starts on. Only works while there are no members. */
    default Outcome begin(Object image) {
        State empty = state();
        if (empty.stableMembers() + empty.candidateMembers() != 0) return Outcome.refused(AttoDeployRouteV1.BUSY, "there are actors already");
        Outcome done = null;
        for (Change change : new Change[]{new Change.Stage(image), new Change.SetTraffic(AttoDeployRouteV1.BUCKETS), new Change.Promote()}) {
            done = run(change, state().epoch());
            if (done.status() != AttoDeployRouteV1.OK) break;
        }
        return done;
    }
}
