# V25 · Find Me offline

## One quick test with an existing V24 walk

1. Open **Saved paths**, pick the walk with two entrances and tap **Test this walk**. Your active map stays unchanged. No JOIN locations are needed.
2. Choose a destination closer to the first entrance. Start near the **second** entrance. Aim at its saved view, include the surroundings and move the phone a few centimetres sideways.
3. Confirm the name and floor at the top. Turn the phone before walking. The blue route should stay in the same corridor. Stop if it points through a wall or to a different floor.

If anything goes wrong, use **EXIT → Copy last test report**. The report contains names, timings and text diagnostics. It contains no pictures and stays on the device until you share it. No video is required to report a failed scan.

## Repair a missed floor

In **Edit path**, drag the slider to the point where you arrived on the landing. The yellow ring shows the sample and Z shows the measured height. Tap **Reached Floor 2** (or the appropriate level), then **Save edited copy**. Check the copy with **Test this walk**. The original walk stays saved.

For new recordings, the up and down buttons mark the next floor. The blue dot starts a fresh trail at the landing. The trail shows right and forward movement. The signed height beside the buttons is measured from the last landing. The full 3D recording continues across stairs.

## Using a project

Choose **Use this walk as active map** (or **Use as first campus path**) to make it available from Home. Replacing the active graph requires confirmation and saves a backup. **Share project** sends the active graph plus saved recordings and their guide photos. On another V25 phone, import the project, tap **Find Me**, then select a destination. An existing V24 project already contains the data that Find Me needs if the walk has saved 3D views.

**Combine separate recordings** is only for two walks with overlapping physical landmarks. Three corresponding destination names such as JOIN A, JOIN B and JOIN C let the app check how the recordings line up. Keep at least 3 m between the farthest pair. Routes crossing those joins remain map previews.

## Limits

- Find Me searches saved 3D views on the selected map. It cannot infer an unmapped room. A duplicated view may be impossible to tell apart. Aim at a different saved view if the app reports multiple matches.
- Search ranks visual features locally, tests up to three candidates per camera frame and waits for consistent position and orientation. It starts from the matched walkable checkpoint, within 2 m horizontally and 1.1 m vertically of the saved camera position. It never jumps to the nearest parallel corridor.
- A long walk can drift. **Scan checkpoint** deliberately verifies another saved point on the route. Streaming continues between scans. Automatic landmark capture and continuous drift correction are separate work.
- Run `flutter test`, `bash tool/scene_test/run.sh` and `flutter build apk --debug` for the software checks. Synthetic images cannot certify real campus lighting, speed or device accuracy.
