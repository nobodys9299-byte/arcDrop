@echo off
title ArcDrop Desktop (Local Server)
cd /d "%~dp0"
start "" http://127.0.0.1:45828
node src\main\standalone.js
