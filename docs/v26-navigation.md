# V26 · Regular AR navigation

## One test with your V25 map

1. Select the upstairs room from Home. In Route Preview, check that you see both entrance photos. Leave Entrance 1 selected.
2. Start AR beside the table at Entrance 2. Aim at the saved view, include fixed details around it and slide the phone sideways a few centimetres. Wait for the title to show Entrance 2 and the blue path to appear. If the view is ambiguous, try a different saved entrance.
3. Check the turn from a safe place before climbing. Keep your eyes on the steps. Check the guide again when safely on the landing. If the path disappears or points the wrong way, stop. Use **Exit → Copy last test report**. The text stays on your phone until shared. It includes names, positions relative to the walk and timing, without images.

## How starts work

For a map with multiple saved 3D views, the photo you select sets the preview. Tap the picture in the camera to cycle through the other guides. Camera recognition checks the saved 3D scenes on the active map, then computes a measured path from the verified entrance. A different view can match first, even on a branch outside the preview. The virtual QR is optional. Once walking, use **Scan checkpoint** to deliberately recheck a view on this route. A saved place alone cannot connect two unmeasured walks.

New captures must have a decodable guide image. Check the picture in the naming dialog. Older single views and measured image maps retain their original scanning method. For a label with missing capture data, use a complete recording or recover the original project. The label cannot reconstruct the scene.

## What changed on stairs

- The line shows up to 6 m ahead, or 8 m of path near a climb or descent. Every displayed point stays within 7.5 m of the local anchor. The line can shorten near an anchor change or an overlapping return flight.
- The arrow looks about a metre along the route. A recent close pass by a corner and continued motion on the next measured segment can advance a missed turn. Drawing farther does not extend that recovery distance.
- Height, path order, off-route checks and real endpoint distance still matter. The app can still drift or lose tracking. It does not measure stair edges or guarantee clearance.

Run `flutter test`, `bash tool/scene_test/run.sh` and `flutter build apk --debug` for the software checks. The native tests exercise the same route and recognition code using simulated positions and camera views.
