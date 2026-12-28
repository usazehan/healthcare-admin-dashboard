# HAD-10 · Evaluate an offline no-show candidate

**Optional after HAD-08.** Give a developer a reproducible way to check training and serving on synthetic data. The deliverable is a local experiment and evaluation report. The dashboard stays in disabled or explicitly simulated mode.

**Read first** — `backend/ml/model-service/src/main.py`, `src/model_service.py` and `src/models/` there, plus `backend/ml/prediction-service/src/models/`. The existing network expects ten features. Several have no source in scheduling. The audited prediction startup passed two arguments to a one-argument loader. HAD-08 removes that startup dependency. Keep this task offline and independent of HAD-09.

## Work

- Define a separate `schedule-v1` feature manifest shared by training and serving, with ordered numeric `day_of_week`, `time_of_day` and `appointment_type` as in [HAD-08](08-no-show.md). Check for exactly three inputs per row and a batch shape of `(N, 3)`. The current preprocessing adds an extra dimension when stacking rows. Reject legacy ten-feature artifacts, missing fields and incompatible versions. Do not fabricate demographics or silently zero-fill fields.
- Create a deterministic synthetic dataset with fictional appointments across multiple dates, a fixed seed, both outcome classes per split and repeated patients. Assign label 1 only to `NO_SHOW` and 0 only to `COMPLETED`. Exclude cancellations and pending visits. Derive features solely from information available at the prediction time.
- Use disjoint chronological windows by appointment start, with training outcomes known before validation and validation outcomes known before testing. Reject duplicate appointment IDs before splitting. Patient IDs are for overlap checks only. Record repeated patients across windows as a limitation. Fit preprocessing on training rows only. Compare a candidate with a constant training-prevalence baseline. Choose settings using validation data and freeze them before scoring the test split. Report split dates, counts, prevalence and both models’ held-out results. Brier score is mean squared probability error. For a positive decision at probability ≥ 0.60, report precision and recall, using null and an explanation for undefined denominators.
- Save the artifact, preprocessing, schema version, clinic zone, seed, code revision, pinned dependencies, split IDs and evaluation output together. Use one local artifact name and explicit version, and one loader signature for both test environments. Do not rely on `latest` or an untrained network. Keep artifacts and datasets out of Git.
- Document one command for generating data, training and evaluating in a clean environment with no external registry. Separate model quality from integration success. Synthetic results establish no real-world predictive validity.

## Acceptance

- [ ] **10a** Identical seeds yield the same examples, split IDs and baseline. Tests reject duplicates, post-outcome inputs, unknown labels and missing features. No held-out rows contribute to fitting, preprocessing, threshold choice or model selection.
- [ ] **10b** Reload the saved artifact in the prediction test environment. Scores on a fixed batch match pre-export scores within `1e-5`. A missing or mismatched artifact fails the offline reload check with a nonzero exit and never selects the demo scorer.
- [ ] **10c** The report includes both models, metric definitions, limitations and reproducible commands. The candidate need not beat the baseline for the pipeline to pass. No model is automatically promoted, no dashboard mode changes and no real patient data is required.

Run `python -m pytest` in both model and prediction services and execute the new offline command twice. Include the comparison and loader check with the task result.
