# Plate models

Silbato uses two small open models, the same pair the `fast-alpr` Python project uses:

| Stage | Model | Project |
|---|---|---|
| Find plates in the frame | `yolo-v9-t-384-license-plate-end2end` (ONNX) | open-image-models (ankandrew) |
| Read the characters | a global `fast-plate-ocr` model (ONNX) | fast-plate-ocr (ankandrew) |

Model weights are not committed to this repo. Check each model's license before redistributing an APK that bundles them.

## Get them

```
pip install fast-alpr open-image-models fast-plate-ocr
python scripts/fetch_models.py
```

That downloads both models through their own libraries and copies them to `app/src/main/assets/models/` as `plate_detector.onnx` and `plate_ocr.onnx`.

## Match the config

Open `app/src/main/assets/models/models.json` and check it against the OCR model's `plate_config.yaml`:
input width and height, channel count (1 = grayscale, 3 = color), the alphabet string in order, the padding character, and the max number of character slots. If these don't match, the app will read garbage.

## Verify before driving

Run the same models in Python on a few of your own dashcam stills and compare with what the app shows. Newer fast-plate-ocr models may add a second output (plate region); the app reads only the first output.
