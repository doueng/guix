ENTRY(_start)

SECTIONS
{
    . = 0x40000000;

    .text.boot : ALIGN(16) {
        KEEP(*(.text.boot))
    }

    .text.vectors : ALIGN(2048) {
        KEEP(*(.text.vectors))
    }

    .text : ALIGN(16) {
        *(.text .text.*)
    }

    .rodata : ALIGN(16) {
        *(.rodata .rodata.*)
    }

    .data : ALIGN(16) {
        *(.data .data.*)
    }

    . = ALIGN(16384);
    __bss_start = .;
    .bss (NOLOAD) : ALIGN(16384) {
        karna_l2_table = .;
        . += 16384;
        *(.bss .bss.*)
        *(COMMON)
    }
    . = ALIGN(16);
    __bss_end = .;

    . = ALIGN(4096);
    __stack_bottom = .;
    . += 65536;
    __stack_top = .;

    /DISCARD/ : {
        *(.eh_frame*)
        *(.note*)
        *(.comment*)
        *(.ARM.*)
    }
}
