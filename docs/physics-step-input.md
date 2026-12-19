# Fixed-step input and completion clock (Minecraft server)

`PhysicsSteps.listen(level, listener)` subscribes to the **loaded dimension**, on
its owning server thread. It fires once before a real native physics submission,
after the previous result has been applied, ordinary push queues drained, and
terrain synchronized. No input event occurs on a game tick skipped because the
worker is late. There is no listener by default and nothing is enqueued,
allocated per callback, or waited for on the empty path.

For example, apply a steady +X force to a lift platform, then instrument the
result without guessing which Minecraft tick simulated it:

```java
var registration = PhysicsSteps.listen(level, input -> {
    Vec3 forceNewtons = new Vec3(1200, 0, 0);
    var result = input.forceAtCenter(platform, forceNewtons);
    if (result == PhysicsSteps.Result.APPLIED) {
        // Record input.sequence() and input.submittedGameTick().
        // This is a real load on this native body, not a completed pose.
    } else {
        // Surface the reason; don't silently replay a past force on a later step.
    }
});
// During normal server ticking or in the existing post-step listener:
var done = PhysicsSteps.latestAccepted(level);
var pose = platform.flightTelemetry();
if (done != null && pose != null && done.sequence() == pose.step()) {
    long latency = done.acceptedGameTick() - done.submittedGameTick();
    long poseAge = pose.ageTicks(level.getGameTime());
    // A recorder should also compare the sequence to its saved submitted id.
}
// When no longer needed, on the server thread:
registration.close();
```

- `latestAccepted` is nonblocking and returns null until the loaded level has
  accepted a valid step, or after engine failure/unload. It advances only after
  applying the completed worker result, **including steps with no new body
  poses**. The same immutable result is returned on repeated reads. Times are
  Minecraft game ticks; a step simulates exactly 0.05 seconds regardless of
  elapsed wall/game time. IDs are local to the loaded dimension, not persistent.
- Compare *both* the requested sequence and the craft's pose sequence. A sleeping
  body may not publish on the dimension's latest step. A null/older frame is not
  evidence that this step was applied to the craft's published pose. A recently
  accepted but late result can have a nonzero age since submission.
- `forceAtCenter` and `forceAt` take **newtons**, **not** N·s. The native
  solver distributes the force across the fixed step. The former tracks the
  moving center of mass; the latter acts at the specified fixed world point and
  can generate rotation. An accepted zero vector uses one slot without waking
  the body. Engine speed caps, other forces and contacts still apply.
- `APPLIED` means the live body received the input for the named step. It
  does not guarantee a published pose (a later removal, rebuild or engine
  failure can invalidate it). Use no world edits, sleeps, waits or heavy work
  inside a listener. Use only this input for same-step loads. Existing
  `CraftHandle.queueLoad` is a different, ordinary **impulse** queue: calling
  it after it has already drained targets a later step.
- Callback input has a **separate** limit of 64 accepted forces per craft and
  4096 per dimension per step, shared across listeners in registration order.
  `BODY_LIMIT` / `LEVEL_LIMIT` mean **not applied**; there is no silent backlog.
  `INACTIVE_BODY` covers wrong-level, parked, removed and unbound bodies.
  `INVALID_INPUT` covers missing data, nonfinite coordinates, world-point
  components beyond ±32,000,000 blocks, or force components whose one-step
  impulse exceeds ±10¹⁵ N·s. `ENGINE_UNAVAILABLE` means no valid engine.
- The input token expires **when its individual callback returns**. A retained
  token cannot write in a later callback or frame (`EXPIRED`); off-thread
  writes return `WRONG_THREAD`. Copy timestamps rather than keeping tokens.
  If a listener throws a runtime or linkage exception it is logged and removed.
  Loads already accepted before that exception remain applied. Registration
  removal is idempotent and all listeners are cleared on level unload.
- The ordinary `queueLoad` return value now actually reports rejection for a
  full 64-entry queue, an anchored/removed craft, a wrong thread or invalid
  input. A successful enqueue isn't an acknowledgment from a physics step.
