package com.groundzero.core

/**
 * Ear-clipping triangulation for simple polygons (building roofs, parks, water).
 * Input must be CCW without the closing vertex. Returns index triples into [poly].
 * Falls back to a fan if the polygon is self-intersecting and clipping stalls.
 */
object Triangulator {
    fun triangulate(poly: List<Vec2>): IntArray {
        val n = poly.size
        if (n < 3) return IntArray(0)
        if (n == 3) return intArrayOf(0, 1, 2)
        val idx = ArrayList<Int>(n).apply { for (i in 0 until n) add(i) }
        val out = ArrayList<Int>((n - 2) * 3)
        var guard = 0
        var i = 0
        while (idx.size > 3 && guard < n * n) {
            guard++
            val m = idx.size
            val ia = idx[(i + m - 1) % m]
            val ib = idx[i % m]
            val ic = idx[(i + 1) % m]
            if (isEar(poly, idx, ia, ib, ic)) {
                out.add(ia); out.add(ib); out.add(ic)
                idx.removeAt(i % m)
                i = if (idx.isEmpty()) 0 else i % idx.size
            } else {
                i = (i + 1) % m
            }
        }
        if (idx.size == 3) {
            out.add(idx[0]); out.add(idx[1]); out.add(idx[2])
        } else if (idx.size > 3) {
            // Degenerate / self-intersecting remainder: fan it so we still draw something.
            for (k in 1 until idx.size - 1) {
                out.add(idx[0]); out.add(idx[k]); out.add(idx[k + 1])
            }
        }
        return out.toIntArray()
    }

    private fun isEar(p: List<Vec2>, idx: List<Int>, ia: Int, ib: Int, ic: Int): Boolean {
        val a = p[ia]; val b = p[ib]; val c = p[ic]
        if ((b - a).cross(c - b) <= 1e-10) return false // reflex or collinear
        for (k in idx) {
            if (k == ia || k == ib || k == ic) continue
            if (pointInTriangle(p[k], a, b, c)) return false
        }
        return true
    }

    private fun pointInTriangle(pt: Vec2, a: Vec2, b: Vec2, c: Vec2): Boolean {
        val d1 = (b - a).cross(pt - a)
        val d2 = (c - b).cross(pt - b)
        val d3 = (a - c).cross(pt - c)
        return d1 >= -1e-10 && d2 >= -1e-10 && d3 >= -1e-10
    }
}
