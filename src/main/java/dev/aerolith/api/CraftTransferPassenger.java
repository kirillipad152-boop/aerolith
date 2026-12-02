package dev.aerolith.api;

/**
 * Opt-in for a non-player entity, such as a seat, that can stay mounted when its craft changes dimensions.
 * The entity must always tick and support being moved in place with its riders, including normal leave/join
 * tracking callbacks. Its world position is transformed with the hull; any additional world-dependent state
 * or pose corrections are the implementation's responsibility.
 */
public interface CraftTransferPassenger {}
