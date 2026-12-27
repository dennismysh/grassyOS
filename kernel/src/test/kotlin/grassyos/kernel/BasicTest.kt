package grassyos.kernel

import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** BASIC.WASM and the programs it writes, both running on the kernel. */
class BasicTest {
    private val setup = freshKernel()
    private val kernel = setup.first
    private val bios = setup.second
    private val shell = Shell(kernel, ZoneOffset.UTC)

    private fun type(command: String): String {
        val before = bios.screen.length
        shell.execute(command)
        return bios.screen.substring(before).replace("\r\n", "\n")
    }

    private fun compile(source: String): String {
        kernel.fs.writeFile(listOf("T.BAS"), source.trimIndent().toByteArray(), 1)
        return type("basic t")
    }

    /** Compile and run a program, and return what it showed. */
    private fun run(source: String, args: String = "", keys: String = ""): String {
        assertContains(compile(source), "Wrote t.WASM")
        bios.type(keys)
        return type("t $args")
    }

    /** What each line of PRINT statements shows, without outer spaces. */
    private fun values(source: String) = run(source).trimEnd().lines().map { it.trim() }

    @Test
    fun `numbers print and calculate the way BASIC does`() {
        assertEquals(
            listOf(
                "7", "-7", "0.3", "0.333333333333333", "1E+20", "1.5E-10", "1024", "3", "1", "-1", "-1", "0", "0", "2",
                "-4", "6", "255", "-9", "0.1", "123456789012345", "-3  3", "8", "5",
            ),
            values(
                """
                PRINT 1 + 2 * 3
                PRINT -(1 + 2 * 3)
                PRINT 0.1 + 0.2
                PRINT 1 / 3
                PRINT 1E20
                PRINT 0.00000000015
                PRINT 2 ^ 10
                PRINT 17 \ 5
                PRINT 7 MOD 3
                PRINT -7 MOD 3
                PRINT 3 > 2
                PRINT 3 < 2
                PRINT NOT -1
                PRINT 6 AND 3
                PRINT NOT 3
                PRINT 2 OR 4
                PRINT &HFF
                PRINT -3 ^ 2
                PRINT .1
                PRINT 123456789012345
                PRINT INT(-2.5); FIX(3.9)
                PRINT (3 > 2) AND 8
                PRINT ABS(-5)
                """,
            ),
        )
    }

    @Test
    fun `text functions`() {
        assertEquals(
            listOf(
                "abcdef", "abc", "ef", "cd", "cdef", "3", "0", "3", "ABC abc", "[ hi ][hi]", "xxx**", "65 A", "12.5 FF",
                "-1  0", "[    ]", "42",
            ),
            values(
                """
                A$ = "abc" + "def": PRINT A$
                PRINT LEFT$(A$, 3)
                PRINT RIGHT$(A$, 2)
                PRINT MID$(A$, 3, 2)
                PRINT MID$(A$, 3)
                PRINT INSTR(A$, "cd")
                PRINT INSTR(A$, "zz")
                PRINT INSTR(3, "ababa", "a")
                PRINT UCASE$("abc"); " "; LCASE$("ABC")
                PRINT "["; " hi "; "]["; TRIM$(" hi "); "]"
                PRINT STRING$(3, "x"); STRING$(2, 42)
                PRINT ASC("A"); CHR$(65)
                PRINT VAL("12.5xyz"); HEX$(255)
                PRINT "a" < "b"; "abc" = "abd"
                PRINT "["; SPACE$(4); "]"
                PRINT STR$(42)
                """,
            ),
        )
    }

    @Test
    fun `loops, tests and jumps`() {
        assertEquals(
            "1 2 3 |3 2 1 |0 0.5 1 |none|1 2 |ab|w3|u3|big|mid|small|1 other 5-9 A-M |odd one|",
            run(
                """
                FOR I = 1 TO 3: PRINT TRIM$(STR$(I)); " ";: NEXT: PRINT "|";
                FOR I = 3 TO 1 STEP -1
                  PRINT TRIM$(STR$(I)); " ";
                NEXT I
                PRINT "|";
                S = .5
                FOR I = 0 TO 1 STEP S: PRINT TRIM$(STR$(I)); " ";: NEXT: PRINT "|";
                FOR I = 5 TO 1: PRINT "never": NEXT: PRINT "none|";
                FOR I = 1 TO 9
                  IF I = 3 THEN EXIT FOR
                  PRINT TRIM$(STR$(I)); " ";
                NEXT
                PRINT "|";
                IF 1 = 1 THEN IF 2 = 3 THEN PRINT "x"; ELSE PRINT "a"; : PRINT "b";
                PRINT "|";
                N = 0: WHILE N < 3: N = N + 1: WEND: PRINT "w"; TRIM$(STR$(N)); "|";
                N = 0: DO: N = N + 1: LOOP UNTIL N >= 3: PRINT "u"; TRIM$(STR$(N)); "|";
                FOR I = 3 TO 1 STEP -1
                  IF I > 2 THEN
                    PRINT "big|";
                  ELSEIF I > 1 THEN
                    PRINT "mid|";
                  ELSE
                    PRINT "small|";
                  END IF
                NEXT
                FOR I = 1 TO 4
                  SELECT CASE I * I - (I > 2) * -9
                    CASE 1, 100: PRINT "1 ";
                    CASE 5 TO 9: PRINT "5-9 ";
                    CASE IS < 2: C$ = "GRASS"
                      SELECT CASE C$
                        CASE "A" TO "M": PRINT "A-M ";
                        CASE ELSE: PRINT "N-Z ";
                      END SELECT
                    CASE ELSE
                      PRINT "other ";
                  END SELECT
                  IF I = 2 THEN X = 5: SELECT CASE X: CASE 5: PRINT "5-9 ";: END SELECT
                  IF I = 3 THEN EXIT FOR
                NEXT
                PRINT "|";
                IF 5 AND 1 THEN PRINT "odd";
                IF 0 THEN PRINT "no" ELSE PRINT " one|"
                """,
            ).trimEnd(),
        )
    }

    @Test
    fun `line numbers, GOSUB and jumps into and out of loops`() {
        assertEquals(
            listOf("1", "2", "3", "sub 10", "sub 20", "back", "two", "gosub two", "after", "in a test", "done"),
            values(
                """
                10 I = 1
                20 PRINT I
                30 I = I + 1: IF I <= 3 THEN 20
                40 X = 10: GOSUB 200: X = 20: GOSUB 200: PRINT "back"
                50 ON 2 GOTO 60, 70
                60 PRINT "one": GOTO 80
                70 PRINT "two"
                80 ON 2 GOSUB 210, 220, 210: PRINT "after"
                90 IF X = 20 THEN GOSUB 230 ELSE PRINT "wrong"
                100 FOR J = 1 TO 5: IF J = 2 THEN GOTO finished
                110 NEXT
                finished:
                120 PRINT "done": END
                200 PRINT "sub"; X: RETURN
                210 PRINT "gosub one": RETURN
                220 PRINT "gosub two": RETURN
                230 PRINT "in a test": RETURN
                """,
            ),
        )
    }

    @Test
    fun `subs and functions have their own variables and can call themselves`() {
        assertEquals(
            listOf("120", "olleh", "5", "1  6", "shared 7", "3  2  1", "hi hi", "x"),
            values(
                """
                DIM SHARED TOTAL, LOG$(5)
                N = 5
                PRINT Fact(N)
                PRINT Reverse$("hello")
                PRINT N
                Show N - 4, "six"
                TOTAL = 6: Add 1: PRINT "shared"; TOTAL
                CALL Count(3): PRINT
                PRINT Twice$(Twice$("")+ "hi") + LOG$(0)
                Early 1: PRINT LOG$(1)
                END

                FUNCTION Fact(N)
                  IF N <= 1 THEN Fact = 1: EXIT FUNCTION
                  Fact = N * Fact(N - 1)
                END FUNCTION
                FUNCTION Reverse$(S$)
                  FOR I = LEN(S$) TO 1 STEP -1
                    Reverse$ = Reverse$ + MID$(S$, I, 1)
                  NEXT
                END FUNCTION
                FUNCTION Twice$(S$)
                  Twice$ = TRIM$(S$ + " " + S$)
                END FUNCTION
                SUB Show(A, B$)
                  DIM T(3)
                  T(A) = LEN(B$) * 2
                  PRINT A; T(A)
                  A = 99
                END SUB
                SUB Add(N)
                  GOSUB doit
                  EXIT SUB
                doit:
                  TOTAL = TOTAL + N
                  RETURN
                END SUB
                SUB Count(N)
                  PRINT N;
                  IF N > 1 THEN Count N - 1
                END SUB
                SUB Early(N)
                  LOG$(N) = "x"
                  IF N THEN EXIT SUB
                  LOG$(N) = "y"
                END SUB
                """,
            ),
        )
    }

    @Test
    fun `arrays and DATA`() {
        assertEquals(
            listOf("60", "cat 3 , comma", "dog 4", "12", "cat", "[]"),
            values(
                """
                DIM A(10), G(3, 4), N$(2)
                FOR I = 0 TO 2: READ A(I): NEXT
                PRINT A(0) + A(1) + A(2)
                FOR I = 1 TO 2: READ N$(I), L: PRINT N$(I); L;
                IF I = 1 THEN READ X$: PRINT X$;
                PRINT : NEXT
                FOR X = 0 TO 3: FOR Y = 0 TO 4: G(X, Y) = X * Y: NEXT Y, X
                PRINT G(3, 4)
                RESTORE animals: READ N$(0): PRINT N$(0)
                DIM N$(2): PRINT "["; N$(0); "]"
                DATA 10, 20, 30
                animals:
                DATA cat, 3, ", comma"
                DATA dog, 4
                """,
            ),
        )
    }

    @Test
    fun `files are written, added to and read back`() {
        assertEquals(
            listOf("one", "two, three", "3  4 five", "1", "0"),
            values(
                """
                OPEN "F.TXT" FOR OUTPUT AS #1
                PRINT #1, "one": PRINT #1, "two, three"
                CLOSE #1
                OPEN "F.TXT" FOR APPEND AS #1: PRINT #1, "3, 4, "; CHR$(34); "five"; CHR$(34): CLOSE
                OPEN "F.TXT" FOR INPUT AS #2
                LINE INPUT #2, A$: PRINT A$
                LINE INPUT #2, A$: PRINT A$
                INPUT #2, X, Y, B$: PRINT X; Y; B$
                PRINT -EOF(2): CLOSE #2
                KILL "F.TXT": PRINT EXISTS("F.TXT")
                """,
            ),
        )
        // Devices are files too.
        run("OPEN \"PRN\" FOR OUTPUT AS #1: PRINT #1, \"on paper\"")
        assertEquals("on paper\r\n", bios.printed.joinToString(""))
    }

    @Test
    fun `INPUT asks again until the answer fits`() {
        assertEquals(
            "Name? Ann, B\nTwo? 1\n?Redo from start\nTwo? 1,x\n?Redo from start\nTwo? 1, 2\nAnn, B 3 \n>raw, line\nraw, line\nq\n",
            run(
                """
                INPUT "Name"; N$
                INPUT "Two"; A, B
                PRINT N$; A + B
                LINE INPUT ">"; L$: PRINT L$
                PRINT INPUT$(1)
                """,
                keys = "Ann, B\r1\r1,x\r1, 2\rraw, line\rq",
            ),
        )
    }

    @Test
    fun `PRINT keeps columns`() {
        assertEquals(
            "a             b\n    x\n     y\n",
            run("PRINT \"a\", \"b\"\nPRINT TAB(5); \"x\"\nPRINT SPC(5); \"y\""),
        )
    }

    @Test
    fun `a program can use its command line, the kernel and the shell`() {
        assertEquals(
            "[one two]\n2\nhi\n/\nfrom the shell\n",
            run(
                """
                PRINT "["; COMMAND$; "]"
                PRINT TRIM$(STR$(SYS(5)))
                H$ = "hi" + CHR$(13) + CHR$(10): R = SYS(2, PTR(H$), LEN(H$))
                B$ = SPACE$(40): N = SYS(28, 1, PTR(B$), 40): PRINT LEFT$(B$, N)
                SHELL "ECHO from the shell"
                """,
                args = "one two",
            ),
        )
    }

    @Test
    fun `mistakes are found when compiling, with their line`() {
        for ((source, message) in listOf(
            "PRINT 1\nPRINT (2" to "Line 2: Expected ) before the end of the line",
            "FOR I = 1 TO 3\nPRINT I" to "Line 1: This FOR has no NEXT",
            "GOTO 50" to "Line 1: There is no label 50 in the main program",
            "A$ = 5" to "Line 1: Expected text before a number",
            "A = \"x\"" to "Line 1: Expected a number, not text",
            "A = 1 + \"x\"" to "Line 1: Text and a number cannot be mixed here",
            "FROB 3" to "Line 1: I don't know the command FROB",
            "PRINT B(2)" to "Line 1: There is no array or FUNCTION named B. Arrays need a DIM.",
            "WHILE 1\nNEXT" to "Line 2: NEXT here, but the WHILE on line 1 needs WEND first",
            "PRINT = 4" to "Line 1: Expected a value before =",
            "SUB A\nPRINT" to "Line 1: A has no END SUB or END FUNCTION",
            "ELSE" to "Line 1: ELSE without IF",
            "X = LEFT$(\"a\")" to "Line 1: LEFT$ needs 2 values",
            "10 PRINT\n10 PRINT\nGOTO 10" to "Line 2: There are two labels 10",
        )) {
            assertContains(compile(source), message)
            assertEquals(null, kernel.fs.stat(listOf("T.WASM")), source)
        }
    }

    @Test
    fun `mistakes while running stop the program with their line`() {
        for ((source, message) in listOf(
            "X = 0\nPRINT 1 / X" to "Division by zero in line 2",
            "DIM A(3)\n\nA(4) = 1" to "Subscript out of range in line 3",
            "RETURN" to "RETURN without GOSUB in line 1",
            "READ X" to "READ past the last DATA in line 1",
            "PRINT \"a\";\nOPEN \"NO.TXT\" FOR INPUT AS #1" to "a\nFile not found in line 2",
            "PRINT SQR(-1)" to "SQR of a negative number in line 1",
            "A(1) = 2\nDIM A(3)" to "Array used before its DIM in line 1",
        )) {
            assertContains(run(source), message)
        }
    }

    @Test
    fun `strings do not leak`() {
        // 60 MB of temporary text in a program that may hold 16 MB.
        assertEquals(
            listOf("done 1001"),
            values(
                """
                DIM W$(10)
                FOR I = 1 TO 20000
                  A$ = STRING$(1000, "a") + Tail$("b")
                  W$(I MOD 10) = MID$(A$, 2) + "c"
                  IF LEN(A$ + "x") <> 1002 THEN PRINT "wrong"
                NEXT
                PRINT "done"; LEN(W$(1))
                FUNCTION Tail$(X$)
                  DIM L$(3): L$(1) = X$: Q$ = L$(1) + X$: Tail$ = X$
                END FUNCTION
                """,
            ),
        )
    }

    @Test
    fun `random numbers stay in range and RANDOMIZE repeats them`() {
        assertEquals(
            listOf("0", "-1"),
            values(
                """
                FOR I = 1 TO 1000: R = RND: IF R < 0 OR R >= 1 THEN BAD = BAD + 1
                NEXT: PRINT BAD
                RANDOMIZE 7: A = RND: B = RND: RANDOMIZE 7: PRINT A = RND AND B = RND
                """,
            ),
        )
    }

    @Test
    fun `a long program with thousands of jumps still loads`() {
        val source = (1..3000).joinToString("\n") { "$it IF X = $it THEN GOTO ${3001 - it}" } +
            "\n3001 PRINT \"end\"\nFOR I = 1 TO 3: GOSUB 9000: NEXT: END\n9000 PRINT I: RETURN"
        kernel.fs.writeFile(listOf("T.BAS"), source.toByteArray(), 1)
        assertContains(type("basic t"), "Wrote")
        assertEquals("end\n 1 \n 2 \n 3 \n", type("t"))
    }

    @Test
    fun `the sample program on a new disk plays`() {
        assertContains(type("basic guess"), "Wrote guess.WASM")
        bios.type((1..100).joinToString("") { "$it\r" })
        val played = type("guess")
        val tries = Regex("That took (\\d+) guesses").find(played)!!.groupValues[1].toInt()
        assertTrue(tries in 1..100)
        assertEquals(tries - 1, Regex("Higher").findAll(played).count())
    }

    @Test
    fun `the compiler reports its own usage and a missing file`() {
        assertContains(type("basic"), "turns file.BAS into file.WASM")
        assertContains(type("basic nothing"), "File not found: nothing.BAS")
        assertTrue(type("basic").lines().all { it.length <= 64 })
    }
}
