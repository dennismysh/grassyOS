; A first program for 86-DOS. To build and run it, type
;	ASM HELLO
;	HEX2BIN HELLO
;	HELLO

	ORG	100H
	PUT	100H

	MOV	DX,TEXT
	MOV	AH,9		;Print a string
	INT	33
	INT	32		;End the program

TEXT:	DB	"Hello from 1981!",13,10,"$"
