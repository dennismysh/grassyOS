; DOSIO  The hardware layer 86-DOS runs on, for grassyOS
;
; 86-DOS calls its hardware through ten entry points at the bottom of
; segment 40H, three bytes each. On a real machine each was a jump to a
; driver. Here each is opcode 0FH and a number, which stop the emulated 8086
; so that 86DOS.WASM can do the work, and then a long return.
;
; The emulator loads the reserved sectors of the disk at segment 40H and
; starts at the first byte. This file is the first sector, 86DOS.COM the rest.
;
; Assemble with Seattle Computer Products' ASM.

DOSSEG:	EQU	80H		;The first sector fills 40H to 7FH
STACK:	EQU	400H		;Top of that sector

	ORG	0
	PUT	100H

	JMP	INIT		;Room for a jump, as 86-DOS expects
	DB	0FH,1,0CBH	;Status: zero clear if a key is waiting
	DB	0FH,2,0CBH	;Console in: wait for a key, into AL
	DB	0FH,3,0CBH	;Console out from AL
	DB	0FH,4,0CBH	;Printer from AL
	DB	0FH,5,0CBH	;Aux in to AL
	DB	0FH,6,0CBH	;Aux out from AL
	DB	0FH,7,0CBH	;Read CX sectors from DX to DS:BX, drive AL
	DB	0FH,8,0CBH	;Write the same way
	DB	0FH,9,0CBH	;Disk changed? AH = 1 for no
	DB	0FH,10,0CBH	;Switch off (not an 86-DOS entry)

INIT:
	DI
	MOV	AX,CS
	MOV	SS,AX
	MOV	SP,STACK
	MOV	DS,AX
	EI
	MOV	SI,INITTAB
	CALL	0,DOSSEG	;Returns DS = first free segment
	MOV	BP,DS
	MOV	DX,100H
	MOV	AH,26		;Set disk transfer address
	INT	33
	MOV	DL,0		;Drive A. 86-DOS moved its drive tables as it
	MOV	AH,14		;started, and only this call finds them again
	INT	33
	PUSH	CS
	POP	DS
	MOV	DX,FCB
	MOV	AH,15		;Open COMMAND.COM
	INT	33
	OR	AL,AL
	JNZ	NOCOM
	MOV	[FCB+14],1	;One-byte records
	MOV	CX,8000H
	MOV	DX,FCB
	MOV	AH,39		;Block read
	INT	33
	JCXZ	NOCOM
	MOV	DS,BP
	MOV	ES,BP
	MOV	DX,80H
	MOV	AH,26
	INT	33
	DI
	MOV	SS,BP
	MOV	SP,[6]
	EI
	XOR	AX,AX
	PUSH	AX
	PUSH	BP
	MOV	AX,100H
	PUSH	AX
	RET	L

NOCOM:
	MOV	DX,NOCOMMES
	MOV	AH,9
	INT	33
	DB	0FH,10

NOCOMMES:
	DB	13,10,"COMMAND.COM is missing from this disk",13,10,"$"

FCB:	DB	1,"COMMAND COM"
	DS	21
	DB	0,0,0,0,0

INITTAB:
	DB	1		;One drive
	DW	DRIVE
	DW	0

; Drive parameters: an 8-inch double-density disk, 77 tracks of 8 sectors.
DRIVE:
	DW	1024		;Bytes in a sector
	DB	1		;Sectors in an allocation unit
	DW	10		;Reserved sectors
	DB	2		;Allocation tables
	DW	96		;Directory entries
	DW	616		;Sectors on the disk
