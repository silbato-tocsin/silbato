"""Download the plate detector and OCR models and copy them into the Android assets folder.

Usage:
    pip install open-image-models "fast-plate-ocr[onnx]"
    python scripts/fetch_models.py [--ocr-model cct-xs-v2-global-model]

Model names change between releases; if one is not found, list the available names with
    python -c "from fast_plate_ocr.inference.hub import AVAILABLE_ONNX_MODELS as m; print(list(m))"
"""
import argparse
import pathlib
import shutil

ASSETS = pathlib.Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "models"


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--detector", default="yolo-v9-t-640-license-plate-end2end")
    p.add_argument("--ocr-model", default="cct-xs-v2-global-model")
    args = p.parse_args()
    ASSETS.mkdir(parents=True, exist_ok=True)

    from open_image_models.detection.core.hub import download_model as dl_det
    det_path = dl_det(args.detector)
    shutil.copy(det_path, ASSETS / "plate_detector.onnx")
    print("detector ->", ASSETS / "plate_detector.onnx")

    from fast_plate_ocr.inference.hub import download_model as dl_ocr
    ocr_path, cfg_path = dl_ocr(args.ocr_model)
    shutil.copy(ocr_path, ASSETS / "plate_ocr.onnx")
    shutil.copy(cfg_path, ASSETS / "plate_config.yaml")
    print("ocr      ->", ASSETS / "plate_ocr.onnx")
    print("Now check models.json against", ASSETS / "plate_config.yaml")


if __name__ == "__main__":
    main()
