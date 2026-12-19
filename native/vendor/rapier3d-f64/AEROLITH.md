Rapier 0.26.1 (Apache-2.0, see LICENSE) with changes for Aerolith, each marked AEROLITH in the source:

- contact constraints are solved to a tolerance, with conjugate gradients over the Gauss-Seidel sweeps (`Accelerator`);
- a contact refinement deadline can end that iteration early after four sweeps, and drops further stiffness refinement
  after the first stiffness correction if out of budget; it never skips integration or collision detection.
- the accelerator caches fixed response weights per run, tracks only impulses its sweep changes, and carries a slot cursor from two-body to one-body batches instead of scanning the contact counts again per iteration;
- a contact that carries much more than its own effective mass gets stiffer, with `contact_sag` as the target for static load;
- warmstart impulses are kept as forces, and those of friction in world space, so that neither a change of the step nor of
  the tangent basis kicks resting bodies;
- every contact point has its own friction coefficient (the original used that of the last point for all four);
- for many modified colliders, the broad phase calculates the same predictive AABBs with read-only parallel workers,
  then updates the sweep-and-prune proxies serially in their original order.
- a large island is solved by several threads: its contacts are coloured so that no two of one colour share a body, each colour
  is split across workers, and the conjugate-gradient sums are combined at a barrier (`parallel_colored.rs`). This fixed
  team is only used with at least 512 active contact manifolds per worker, and needs at least three workers for
  time-budgeted solving. Independent islands still run in parallel.
- large two-body SIMD batches in the colored solver build their constraint rows in
  parallel, writing disjoint slices in the original order; contact solving and
  reduction order are unchanged;
- broad-phase pair emission (`broad_phase_multi_sap.rs`) and active island contact selection (`narrow_phase.rs`) sort contacts
  deterministically so identical worlds settle reproducibly across runs.
- the parallel solver's barrier spins briefly, then yields and sleeps if a worker is still waiting to be scheduled.
- a disabled motion-only accessor lets Aerolith advance contact-free craft without queuing collider updates; re-enabling uses the normal tracked API.
