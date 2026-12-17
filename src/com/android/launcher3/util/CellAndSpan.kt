package com.android.launcher3.util

/**
 * Base class which represents an area on the grid.
 *
 * Public JVM fields and constructors are retained for Java callers.
 */
open class CellAndSpan {
    @JvmField
    var cellX: Int = -1

    @JvmField
    var cellY: Int = -1

    @JvmField
    var spanX: Int = 1

    @JvmField
    var spanY: Int = 1

    constructor()

    constructor(cellX: Int, cellY: Int, spanX: Int, spanY: Int) : this() {
        this.cellX = cellX
        this.cellY = cellY
        this.spanX = spanX
        this.spanY = spanY
    }

    open fun copyFrom(copy: CellAndSpan) {
        cellX = copy.cellX
        cellY = copy.cellY
        spanX = copy.spanX
        spanY = copy.spanY
    }

    open override fun toString(): String =
        "($cellX, $cellY: $spanX, $spanY)"
}
