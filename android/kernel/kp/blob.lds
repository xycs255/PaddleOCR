/* KP 本体的部分链接（ld -r）：模拟 KP 自己的 kpimg.lds 里那几个靠位置定义的符号。
 * hook 跳板模板（_transitN / _fp_transitN）要按顺序排、后面紧跟 *_end 符号（KP 按 end-start 拷贝模板）；
 * KP_EXPORT_SYMBOL 表在 .kp.symbol，前后要有 _kp_symbol_start/_end。 */
SECTIONS
{
    .text : {
        *(.transit0.text)
        _transit0_end = .;
        *(.transit4.text)
        _transit4_end = .;
        *(.transit8.text)
        _transit8_end = .;
        *(.transit12.text)
        _transit12_end = .;
        *(.fp.transit0.text)
        _fp_transit0_end = .;
        *(.fp.transit4.text)
        _fp_transit4_end = .;
        *(.fp.transit8.text)
        _fp_transit8_end = .;
        *(.fp.transit12.text)
        _fp_transit12_end = .;
        *(.text .text.*)
    }
    .rodata : { *(.rodata .rodata.*) }
    /* 导出表放可写的 .data：symbol_init() 开机时会改表项（算 hash） */
    .data : {
        *(.data .data.*)
        . = ALIGN(16);
        _kp_symbol_start = .;
        KEEP(*(.kp.symbol))
        _kp_symbol_end = .;
    }
    .bss : { *(.bss .bss.* COMMON) }
    /DISCARD/ : { *(.comment) *(.note.*) *(.eh_frame) *(.discard) *(.discard.*) }
}
