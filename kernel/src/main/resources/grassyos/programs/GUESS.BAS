' GUESS.BAS: a sample program.
' BASIC GUESS makes GUESS.WASM. Then GUESS plays it.
PRINT "I am thinking of a number from 1 to 100."
SECRET = INT(RND * 100) + 1
DO
  INPUT "Your guess"; G
  TRIES = TRIES + 1
  IF G < SECRET THEN PRINT "Higher."
  IF G > SECRET THEN PRINT "Lower."
LOOP UNTIL G = SECRET
PRINT "Yes! That took"; TRIES; "guesses."
