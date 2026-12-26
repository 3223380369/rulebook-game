@echo off
chcp 65001 >nul
echo 正在拉取省内存双模型（qwen2.5:1.5b 与 qwen2.5:3b）...
ollama pull qwen2.5:1.5b
ollama pull qwen2.5:3b
echo 如需更多不同模型，可手动运行：
echo   ollama pull llama3.2:3b
echo   ollama pull gemma2:2b
echo   ollama pull deepseek-r1:1.5b
pause
