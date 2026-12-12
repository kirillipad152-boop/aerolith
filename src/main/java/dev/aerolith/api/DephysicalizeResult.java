package dev.aerolith.api;

import java.util.Objects;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;

/** Result of a server-side attempt to restore a parked craft to ordinary world blocks. */
public record DephysicalizeResult(Status status, @Nullable BlockPos position) {
    public DephysicalizeResult {
        Objects.requireNonNull(status, "status");
        if (position != null) position = position.immutable();
    }

    public boolean succeeded() {
        return status == Status.RESTORED;
    }

    public enum Status {
        RESTORED,
        INVALID_CRAFT,
        BUSY,
        PERMISSION_DENIED,
        OCCUPIED,
        NOT_PARKED,
        MISALIGNED,
        UNLOADED,
        OBSTRUCTED,
        UNSUPPORTED_BLOCK,
        LOOSE_FLUID,
        EXTRA_MASS,
        VETOED,
        FAILED
    }
}
