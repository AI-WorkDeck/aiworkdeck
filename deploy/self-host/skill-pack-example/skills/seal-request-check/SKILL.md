---
name: seal-request-check
description: 用印前核对申请单、合同定稿和授权文件是否一致，列出不能盖章的原因。
license: 仅供本公司使用
metadata:
  version: "1.0.0"
  author: 青禾法律科技
  language: "zh-CN, en-US"
  aiworkdeck-display-name: 用印申请核对
  aiworkdeck-triggers: "用印核对, 核对用印, 盖章前检查"
---
# 用印申请核对

## 步骤

1. 找到三样东西：用印申请单、合同定稿、审批记录或授权书。缺哪一样，先告诉用户。
2. 按 `references/checklist.md` 逐项核对。
3. 用表格给出结果，列名是：核对项、申请单、合同、是否一致、说明。
4. 最后一行写结论：「可以用印」，或「暂不能用印」加上原因。

## 要求

- 只比较文件里写明的内容。看不清或没有的，写「无法核对」，不要当作一致。
- 结尾写明：本核对由 AI 完成，用印前由经办人复核。
