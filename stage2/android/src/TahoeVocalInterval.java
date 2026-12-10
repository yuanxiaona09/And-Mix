package dev.amautomix.diagnostics;

/** One decoded network vocalActivity interval. Times are song seconds. */
record TahoeVocalInterval(double startSeconds, double endSeconds, int strength) {}
