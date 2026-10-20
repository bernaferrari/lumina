package com.lumina.ui.platform

/** Where Saved computers keeps its Add button while the list has computers. */
enum class SavedComputersAddPlacement {
    /** Android: an extended floating button at the bottom end, in reach of the thumb. */
    Floating,

    /** iOS before 26, where Compose draws the bar: a "+" at the bar's trailing end. */
    TopBarIcon,

    /** Desktop: a labelled button in the page header, beside the title. */
    Header,

    /** iOS 26: the system toolbar holds "+", so the page draws none. */
    SystemToolbar,
}

/** This platform's [SavedComputersAddPlacement] when Compose draws the navigation bar. */
expect val savedComputersAddPlacement: SavedComputersAddPlacement
