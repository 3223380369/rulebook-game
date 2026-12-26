#!/usr/bin/env bash
# 使用 Ollama 拉取本游戏默认分配的多个本地模型
set -e
echo "拉取默认模型（可先只跑前两个体验省内存双模型模式）..."
ollama pull qwen2.5:1.5b
ollama pull qwen2.5:3b
read -r -p "是否继续拉取其余 3 个模型（llama3.2:3b / gemma2:2b / deepseek-r1:1.5b）？[y/N] " ans
if [[ "$ans" == "y" || "$ans" == "Y" ]]; then
  ollama pull llama3.2:3b
  ollama pull gemma2:2b
  ollama pull deepseek-r1:1.5b
fi
echo "完成！启动游戏: python run_dev.py"
