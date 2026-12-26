@echo off
chcp 65001 >nul
cd /d "%~dp0"
py -3 -c "import MetaTrader5" 2>nul || py -3 -m pip install MetaTrader5
py -3 app.py
pause
