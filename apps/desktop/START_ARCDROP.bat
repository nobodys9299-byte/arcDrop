@echo off
title ArcDrop Desktop
cd /d "%~dp0"
if not exist "node_modules\electron" (
  echo Installing ArcDrop Desktop dependencies...
  call npm install
)
call npm start
