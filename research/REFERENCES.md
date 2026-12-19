# VisionEye Verified Research References

All benchmark metrics, dataset comparisons, and architectural citations used across `research/` originate from the verified primary sources cataloged below and exported to [`REFERENCES.bib`](./REFERENCES.bib).

---

## 1. Object Detection (COCO & Real-Time Architectures)

1. **Redmon et al. (2016)** — *"You Only Look Once: Unified, Real-Time Object Detection"*, Proc. IEEE CVPR 2016, pp. 779–788. DOI: `10.1109/CVPR.2016.91`.
2. **Jocher (2020)** — *"Ultralytics YOLOv5 / YOLOv5u"*, DOI: `10.5281/zenodo.3908559`, Official Docs: `https://docs.ultralytics.com/models/yolov5/` *(COCO `val2017` `640×640` `mAP50-95`, Params, FLOPs, EPYC 9655 ONNX FP32 & RTX PRO 6000 TRT 11.5 FP16 latencies)*.
3. **Jocher, Chaurasia & Qiu (2023)** — *"Ultralytics YOLOv8"*, Official Docs: `https://docs.ultralytics.com/models/yolov8/` *(Base `YOLOv8n` architecture used by VisionEye `NAVIGATE` mode: `37.3` `mAP50-95`, `3.2M` params, `8.7B` FLOPs)*.
4. **Jocher & Qiu (2024)** — *"Ultralytics YOLO11"*, Official Docs: `https://docs.ultralytics.com/models/yolo11/` *(Base `YOLO11n` architecture fine-tuned for VisionEye `CURRENCY` mode: `39.5` `mAP50-95`, `2.6M` params, `6.5B` FLOPs on COCO `val2017`)*.
5. **Lin et al. (2014)** — *"Microsoft COCO: Common Objects in Context"*, ECCV 2014, pp. 740–755 *(80-class dataset behind `coco_labels.txt`)*.

## 2. Semantic Segmentation (ADE20K & Cityscapes Walkable Path Assistance)

6. **Chen et al. (2017)** — *"Rethinking Atrous Convolution for Semantic Image Segmentation"* (`DeepLabv3`), arXiv: `1706.05587`, `https://arxiv.org/abs/1706.05587`.
7. **Sandler et al. (2018)** — *"MobileNetV2: Inverted Residuals and Linear Bottlenecks"*, IEEE/CVF CVPR 2018, pp. 4510–4520, arXiv: `1801.04381`.
8. **TensorFlow Research Models (2018)** — *"DeepLab Model Zoo"*, `https://github.com/tensorflow/models/blob/master/research/deeplab/g3doc/model_zoo.md` *(Primary metrics for `mobilenetv2_ade20k_train`: `32.04%` val mIoU, `75.41%` pixAcc, `OS=16`; Cityscapes `mobilenetv2_coco_cityscapes_trainfine`: `70.71%` val mIoU, `21.27B` MAdds)*.
9. **Paul (2021)** — *"Lite DeepLabV3 MobileNetV2 ADE20K (`sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2`)"*, TensorFlow Hub, `https://github.com/tensorflow/tfhub.dev/blob/master/assets/docs/sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2.md` *(Exact upstream TFLite model deployed in VisionEye `PATH_ASSISTANCE` mode; Apache-2.0)*.
10. **Yu et al. (2020/2021)** — *"BiSeNet V2: Bilateral Network with Guided Aggregation for Real-Time Semantic Segmentation"*, IJCV / arXiv: `2004.02147` *(Cityscapes `73.4%` val / `72.6%` test mIoU at `156 FPS` GTX 1080 Ti; Tables 2, 6, 7 — upstream architecture of VisionEye's preserved fallback `bisenetv2_cityscapes.tflite`)*.
11. **Xie et al. (2021)** — *"SegFormer: Simple and Efficient Design for Semantic Segmentation with Transformers"*, NeurIPS 2021 / arXiv: `2105.15203` *(Tables 1 & 2 providing consistent ADE20K and Cityscapes comparisons for FCN-MNV2, PSPNet-MNV2, DeepLabV3+-MNV2, and SegFormer-B0..B2)*.
12. **Poudel, Liwicki & Cipolla (2019)** — *"Fast-SCNN: Fast Semantic Segmentation Network"*, BMVC 2019 / arXiv: `1902.04502` *(Cityscapes `68.0%` test / `68.62%` val mIoU, `1.11M` params; Tables 4–6)*.
13. **Hong et al. (2021)** — *"Deep Dual-Resolution Networks for Real-Time and Accurate Semantic Segmentation of Road Scenes"* (`DDRNet`), arXiv: `2101.06085` *(`DDRNet-23-slim` `77.8%` val / `77.4%` test mIoU, `5.7M` params, `36.3` GFLOPs; Tables IV, IX, XI)*.
14. **Cordts et al. (2016)** — *"The Cityscapes Dataset for Semantic Urban Scene Understanding"*, IEEE CVPR 2016, pp. 3213–3223.
15. **Zhou et al. (2017)** — *"Scene Parsing Through ADE20K Dataset"*, IEEE CVPR 2017, pp. 633–641.

## 3. Face Verification & Biometric Assistance (`PEOPLE`)

16. **Chen et al. (2018)** — *"MobileFaceNets: Efficient CNNs for Accurate Real-Time Face Verification on Mobile Devices"*, CCBR 2018 / arXiv: `1804.07573` *(Table 2 CASIA-Webface uniform protocol comparing MobileNetV1, ShuffleNet, MobileNetV2, MobileFaceNet-S/M/112×112 on LFW, AgeDB-30, and Snapdragon 820 NCNN 4-thread CPU ms; Table 3 MS-Celeb-1M comparison)*.

## 4. Indian Currency Recognition & Assistive Systems Literature (`CURRENCY` & System Design)

17. **Singh, Chauhan, Kanroo, Verma & Goyal (2022)** — *"IPCRF: An End-to-End Indian Paper Currency Recognition Framework for Blind and Visually Impaired People"*, *IEEE Access*, Vol. 10, pp. 90726–90744, DOI: `10.1109/ACCESS.2022.3202007` *(Documents the >50,000-image Indian paper currency dataset, `IPCRNet`, and Android assistive app `Roshni-Currency recognizer` improving accuracy >2% over tested baselines)*.
18. **Joshi, Yadav & Dutta (2020)** — *"YOLO-v3 Based Currency Detection and Recognition System for Visually Impaired Persons"*, *2020 IC3A*, DOI: `10.1109/IC3A48958.2020.233314` *(Demonstrates YOLO real-time localization for Indian banknotes)*.
19. **Pasumarthy et al. (2022)** — *"An Indian Currency Recognition Model for Assisting Visually Impaired Individuals"*, *2022 IEEE RASSE*, DOI: `10.1109/RASSE54974.2022.9989624`.
20. **Davanthapuram, Yu & Saniie (2021)** — *"Visually Impaired Indoor Navigation using YOLO Based Object Recognition, Monocular Depth Estimation and Binaural Sounds"*, *2021 IEEE EIT*, DOI: `10.1109/EIT51626.2021.9491913`.
21. **Google LLC (2024)** — *"ML Kit On-Device Text Recognition v2 (16.0.1) & Face Detection (16.1.7)"*, `https://developers.google.com/ml-kit`.
