# V24 offline entrances and checkpoints

Use V24 on both Android phones. Keep a separate copy of the original project. Previously saved entrances still use their original image-based reader. Record a fresh entrance to exercise the new scanner.

## Quick test on level ground

1. Start recording a short path. At a doorway, tap **Add entrance**. Include the frame and a permanent sign, corner or other distinctive details. Slide the phone sideways about 25 cm and move partway back. Keep those details visible. Turning in place gives the phone too little information about depth.
2. Tap **Save entrance** after the app recognizes the view again. The guide photo is included in the shared project. Keep people and private information out of frame.
3. Walk a few metres, use **Add entrance** again at a different location and give it another name. Continue to a destination, save the path and publish it to the active map. Share the project.
4. Close and reopen the app, or import the project on a second phone with networking off. Select the first entrance and your destination. Try an unrelated doorway first. The route should stay hidden. Then match the saved photo and move the phone a few centimetres. Check the start position and path direction before walking.
5. At the second saved point tap **Scan checkpoint**, choose its name, and match that view. The route should continue at that location. Check that the ribbon advances as you walk past the next few metres. Repeat in the reverse direction from another starting entrance.

The virtual QR toggle only controls visual feedback. A scan requires distinctive, stable surroundings and ARCore tracking. Two look-alike locations can still be confused. Stop if the path appears on the wrong side, floor or direction. Use **Copy diag** to capture the session log. Test flat routes first.

## Compatibility and checks

Projects containing new scenes use ar_campus_nav.project.v2. V24 also opens v1 projects. The new data contains a guide PNG and an ARS1 model. Each landmark has three coordinates in metres and two ORB descriptors relative to a checkpoint. The model is limited to 384 landmarks. The walkable route point is stored separately from the virtual marker.

Re-lock is deliberate. Only saved checkpoints on the selected path appear. An additional scan re-establishes the original route frame near the chosen point and accounts for its elevation. Local anchor streaming continues to handle rendering between scans. It cannot by itself measure drift.

Run the following commands from the repository root.

```sh
flutter test
bash tool/scene_test/run.sh
flutter build apk --debug
```

The desktop check downloads checksum-pinned OpenCV 4.9 and ARCore 1.46 dependencies for synthetic camera and pose tests. The Android app packages OpenCV 4.12. The tests cannot establish real camera reliability, performance, lighting tolerance or cross-phone accuracy.
