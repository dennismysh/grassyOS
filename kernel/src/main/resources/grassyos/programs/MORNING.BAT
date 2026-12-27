@ECHO OFF
REM Runs each time grassyOS starts. Change it, or delete it, as you like.
ECHO.
DATE
TIME
ECHO.
IF NOT EXIST /TODO.TXT GOTO EMPTY
ECHO To do:
TYPE /TODO.TXT
GOTO END
:EMPTY
ECHO Nothing to do. To add something, type:
ECHO ECHO Water the plants ^>^> /TODO.TXT
:END
