# 8BP AI Ball Trajectory Predictor — Native Android APK

A native Android application that overlays the official 8 Ball Pool mobile game and predicts real-time physical trajectories for both the cue ball and object balls using local 2D billiards physics, continuous collision detection, geometric cushion reflections, multi-rail bank shot calculations, and computer vision.

---

## Key Features

1. **Automatic Table Recognition (`TableDetector.kt`)**
   - High-speed color segmentation across green, blue, and red table felts.
   - Profile scanning detects inner cushion boundaries and 6 standard pockets.
   - Computes table aspect ratio, playing surface dimensions, and ball radius.

2. **Automatic Ball Detection (`BallDetector.kt`)**
   - Radial symmetry and Hough circle candidate voting.
   - Non-Maximum Suppression (NMS) removes duplicate detections.
   - HSV color classification determines ball types (Cue Ball, 8-Ball, Solids vs Stripes) and ball numbers (1–15).
   - Confidence scoring flags uncertain detections.

3. **Continuous 2D Billiards Physics Engine (`PhysicsEngine.kt`)**
   - Swept circle continuous collision detection (CCD) prevents fast-moving balls from tunneling.
   - Elastic momentum transfer with configurable ball-to-ball restitution ($e$).
   - Normal and tangential cushion reflection with rail damping.
   - Rolling felt friction stopping distance ($v^2 / (2 \mu g)$).
   - Topspin, backspin (draw), and sidespin (english) mechanics.
   - Pocket capture radius and speed thresholding.

4. **Multi-Segment Trajectory Prediction (`TrajectoryPredictionEngine.kt`)**
   - Solid Neon Green path: Primary predicted cue-ball trajectory.
   - Solid Vibrant Orange path: Struck object-ball trajectory.
   - Dashed White path: Multi-rail extended or bank routes.
   - Red circular markers: Ball collision contact points and ghost ball position.
   - Blue circular markers: Cushion rebound vertices.
   - Circular glowing highlights: Predicted pocket entry.
   - Estimated cut angles, travel distances, and confidence meters.

5. **Multi-Rail Bank Shot Engine (`BankShotCalculator.kt`)**
   - Calculates 1-rail, 2-rail, 3-rail, and 4-rail bank shots using geometric virtual reflection (mirroring pockets across cushions).
   - Line-of-sight obstruction checking against all other obstacle balls.
   - Evaluates required cue contact angle, incidence angle, and pocket feasibility.

6. **Candidate Shot Generator (`ShotCandidateGenerator.kt`)**
   - Prioritizes direct pots, cut shots, bank shots, combination shots, and safety defense.
   - Ranks candidates by probability of pocketing and difficulty score (1–10).

7. **Floating Transparent Overlay & HUD (`OverlayService.kt` & `TransparentOverlayView.kt`)**
   - Runs via Android `WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY`.
   - Compact floating draggable pill control.
   - Toggles: Predict, Bank Shots, Shot Candidates, Force & Spin dialog, Pass-Through Mode, and Table Calibration.
   - Pass-through mode allows playing without UI interception.

8. **Live Ball Tracking (`BallTracker.kt`)**
   - Correlates ball positions across frames.
   - Estimates velocities and records historical motion trails.
   - Detects live shot execution and recalculates remaining path.

9. **Interactive Aim Lab Simulator (`MainActivity.kt`)**
   - Built-in interactive table canvas to test physics, drag aiming angles, trigger simulated shots, and adjust power without opening an external game.
   - Force slider (0% to 100%) and 2D spin/english contact pad.
   - Physics calibration controls: friction, cushion bounce, ball restitution, and radii.

---

## Architecture Overview

```
com.example
├── MainActivity.kt                  # M3 App UI, Aim Lab, Calibration, Service launcher
├── OverlayService.kt                # Foreground Service with floating WindowManager HUD
├── ScreenCaptureManager.kt          # Android MediaProjection frame grabber
├── TableDetector.kt                 # Table felt segmentation & cushion boundaries
├── BallDetector.kt                  # Radial symmetry, Hough circles, HSV color classification
├── BallTracker.kt                   # Multi-frame velocity estimation & motion trails
├── TrajectoryPredictionEngine.kt    # Multi-bounce raycasting & trajectory solver
├── PhysicsEngine.kt                 # 2D continuous collision & spin physics
├── BankShotCalculator.kt            # Multi-rail bank shot virtual reflection geometry
├── ShotCandidateGenerator.kt        # Direct pot, cut, combo, bank & safety shot ranker
├── CalibrationManager.kt            # SharedPreferences persistence for physics parameters
├── TransparentOverlayView.kt        # Native Canvas renderer for paths, markers, HUD
└── model/
    └── PoolModels.kt                # Point2D math, Ball, Cushion, Pocket, Trajectory data
```

---

## Permissions & Android Setup

- `SYSTEM_ALERT_WINDOW`: Draws floating trajectory lines and control menu over games.
- `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_MEDIA_PROJECTION`: Captures game screen for computer vision analysis.
- `POST_NOTIFICATIONS`: Manages ongoing foreground service status.

All captured frames are processed entirely on-device and never transmitted over the network.
