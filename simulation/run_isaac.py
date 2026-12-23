"""Replay branch tracks in the main project's Isaac Sim Franka driver, without a network listener."""

import argparse
from bisect import bisect_left
import csv
import json
import math
from pathlib import Path
import sys
import time

from ka_replay import Plan, TRACKS, angle, check, normalized, stats


def pose(arm):
    import numpy as np
    _, position, rotation = arm.get_current_state()
    def flat(values):
        if hasattr(values, "numpy"):
            values = values.numpy()
        return np.asarray(values, dtype=float).reshape(-1).tolist()
    xyz = flat(position)
    if len(xyz) != 3 or not all(map(math.isfinite, xyz)):
        raise ValueError("Invalid end-effector position")
    return xyz, normalized(flat(rotation))


def run_case(app, driver, plan, folder):
    import numpy as np
    import omni.timeline
    from isaacsim.core.simulation_manager import SimulationManager as simulation
    from motion import compose
    import warp as wp
    wp.set_device("cpu")
    arm = driver._franka
    if not omni.timeline.get_timeline_interface().is_playing():
        omni.timeline.get_timeline_interface().play()
        app.update()
    arm.reset_to_default_pose()
    arm.set_dof_velocities([0.0] * 9)
    for _ in range(25):
        simulation.step()
    home, base = pose(arm)
    clock = omni.timeline.get_timeline_interface()
    dt = float(simulation.get_physics_dt())
    if not 0 < dt < .2:
        raise RuntimeError("Invalid physics timestep")
    origin = simulation.get_simulation_time()
    start_step = simulation.get_num_physics_steps()
    start = time.monotonic()
    errors, offsets = [], []
    markers = plan.frames[-1]["ns"]
    elapsed = 0.0
    with (folder / "trace.csv").open("w", newline="") as stream:
        out = csv.writer(stream)
        out.writerow(["simulation_s", "input_s", "target_w", "target_x", "target_y", "target_z",
                      "actual_w", "actual_x", "actual_y", "actual_z", "x_m", "y_m", "z_m",
                      "angle_error_deg", "tcp_offset_mm", "seq_left", "seq_right"])
        while True:
            if not app.is_running() or not clock.is_playing() or (folder.parent / "STOP").exists():
                raise InterruptedError("STOP")
            if time.monotonic() - start > 300:
                raise TimeoutError("No progress within wall-time budget")
            t = min(plan.duration, (len(errors)+1) * dt)
            # The local motion.py uses right multiplication for tool-relative deltas.
            goal = normalized(compose(base, plan.sample(t)))
            arm.set_end_effector_pose(position=np.array(home), orientation=np.array(goal),
                                      ik_method=driver.IK_METHOD)
            simulation.step()
            elapsed = simulation.get_simulation_time() - origin
            if simulation.get_num_physics_steps() - start_step != len(errors)+1:
                raise RuntimeError("Expected exactly one physics step per target")
            if abs(elapsed - (len(errors)+1)*dt) > max(.001, .05*dt):
                raise RuntimeError(f"Unexpected physics time at step {len(errors)+1}: {elapsed}")
            position, actual = pose(arm)
            errors.append(angle(actual, goal))
            offsets.append(1000 * math.dist(home, position))
            right = bisect_left(plan.times, t)
            out.writerow([elapsed, t, *goal, *actual, *position, errors[-1], offsets[-1],
                          plan.frames[right-1]["seq"], plan.frames[right]["seq"]])
            if offsets[-1] > 50:
                raise RuntimeError("Position deviation above 50 mm; stopped")
            if t >= plan.duration:
                break
    return dict(status="MEASURED", steps=len(errors), source_end_ns=markers, simulation_s=elapsed,
                engine=simulation.get_active_physics_engine(), dt_s=dt,
                wall_s=time.monotonic()-start, start_xyz_m=home, base_wxyz=base,
                max_error_deg=max(errors), p95_error_deg=sorted(errors)[math.ceil(.95*len(errors))-1],
                final_error_deg=errors[-1], max_offset_mm=max(offsets), final_offset_mm=offsets[-1])


def capture_end(app, folder):
    import omni.timeline
    from omni.kit.viewport.utility import get_active_viewport, capture_viewport_to_file
    clock = omni.timeline.get_timeline_interface()
    clock.pause()
    path = folder / "preview.png"
    for _ in range(15):
        app.update()
    capture_viewport_to_file(get_active_viewport(), str(path))
    for _ in range(80):
        app.update()
        if path.exists() and path.stat().st_size:
            return path.name
    raise RuntimeError("Viewport did not deliver an image")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sessions", type=Path, default=Path("sessions.json"))
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--case", action="append", help="Exact session ID, repeatable")
    parser.add_argument("--track", choices=(*TRACKS, "all"), default="output")
    parser.add_argument("--mode", choices=("confirm", "full"), default="full")
    parser.add_argument("--inspect", action="store_true", help="Check inputs only; no Isaac Sim")
    parser.add_argument("--capture", action="store_true", help="Save a viewport image at the end of each replay")
    args, kit_options = parser.parse_known_args()
    if any(not x.startswith("--/") for x in kit_options):
        parser.error("Unknown argument")
    sys.argv[1:] = kit_options
    cases = json.loads(args.sessions.read_text(encoding="utf-8"))
    if args.case:
        cases = [case for case in cases if case["id"] in args.case]
        if {c["id"] for c in cases} != set(args.case):
            parser.error("Unknown case")
    if not cases or len({c["id"] for c in cases}) != len(cases):
        raise ValueError("Missing or duplicate sessions")
    for case in cases:
        check(case)
    root = args.out.resolve()
    root.mkdir(parents=True, exist_ok=False)
    records = [stats(c) for c in cases]
    (root / "preflight.json").write_text(json.dumps(records, indent=2))
    print(f"INPUTS: {len(cases)} cases, {sum(r['samples'] for r in records)} samples", flush=True)
    if args.inspect:
        return
    from isaacsim import SimulationApp
    app = SimulationApp({"headless": True, "width": 960, "height": 540, "multi_gpu": False, "limit_cpu_threads": 6,
                         "disable_viewport_updates": not args.capture})
    driver = None
    try:
        from modules.executor.isaac_driver import OmniDriver
        import carb
        import omni.physx.bindings._physx as physx
        carb.settings.get_settings().set_int(physx.SETTING_NUM_THREADS, 0)
        driver = OmniDriver(app, device="cpu")
        driver.connect()
        if args.capture:
            from isaacsim.core.utils.viewports import set_camera_view
            set_camera_view(eye=[1.45, -1.3, 1.05], target=[0.27, 0, 0.35])
        print("FRANKA_READY", flush=True)
        for case in cases:
            for track in TRACKS if args.track == "all" else [args.track]:
                if (root / "STOP").exists():
                    return
                folder = root / f"{case['id']}-{track}"
                folder.mkdir()
                row = dict(session=case["id"], track=track, mode=args.mode, run_id=root.name,
                           source_sha256=case["source_sha256"],
                           mapping="identity_tool_local_unconfirmed")
                try:
                    plan = Plan(case, track, args.mode)
                except ValueError as error:
                    row.update(status="REJECTED", reason=str(error))
                else:
                    try:
                        row.update(run_case(app, driver, plan, folder))
                        if args.capture:
                            row["preview"] = capture_end(app, folder)
                    except Exception as error:
                        row.update(status="STOPPED" if isinstance(error, InterruptedError) else "FAILED",
                                   reason=repr(error))
                with (root / "results.jsonl").open("a") as f:
                    f.write(json.dumps(row, allow_nan=False) + "\n")
                print(json.dumps(row), flush=True)
                if row["status"] in ("STOPPED", "FAILED"):
                    raise RuntimeError(row["reason"])
    except BaseException:
        import traceback
        traceback.print_exc()
        raise
    finally:
        if driver is not None:
            driver.shutdown()
        app.close(exit_code=int(sys.exc_info()[0] is not None))


if __name__ == "__main__":
    main()
