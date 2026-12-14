package com.prismraw.camera;

import android.graphics.Bitmap;

/**
 * 把逐行循环摊到多个核上。每个线程只写自己那一段，跨段只读的边界行在开工前先拷一份，
 * 所以结果与单线程逐行版本逐像素一致。
 */
final class RowBands {
    interface Rows { void row(int y); }

    interface Band { void band(int from, int to, int[] previous, int[] next); }

    private RowBands() {}

    static int count(int height) {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(Math.min(8, cores), height));
    }

    static void run(Bitmap bitmap, Rows job) {
        int height = bitmap.getHeight(), width = bitmap.getWidth();
        int count = count(height);
        Thread[] workers = new Thread[count];
        for (int i = 0; i < count; i++) {
            final int from = height * i / count, to = height * (i + 1) / count;
            workers[i] = new Thread(() -> { for (int y = from; y < to; y++) job.row(y); }, "jpeg-rows-" + i);
            workers[i].start();
        }
        join(workers);
    }

    static void runBands(Bitmap bitmap, Band job) {
        int height = bitmap.getHeight(), width = bitmap.getWidth();
        int count = count(height);
        int[][] above = new int[count][], below = new int[count][];
        for (int i = 1; i < count; i++) {
            int top = height * i / count - 1;
            above[i] = new int[width];
            bitmap.getPixels(above[i], 0, width, 0, top, width, 1);
        }
        for (int i = 0; i + 1 < count; i++) {
            int bottom = height * (i + 1) / count;
            if (bottom >= height) continue;
            below[i] = new int[width];
            bitmap.getPixels(below[i], 0, width, 0, bottom, width, 1);
        }
        Thread[] workers = new Thread[count];
        for (int i = 0; i < count; i++) {
            final int from = height * i / count, to = height * (i + 1) / count;
            final int[] previous = i == 0 ? null : above[i], next = i + 1 == count ? null : below[i];
            workers[i] = new Thread(() -> job.band(from, to, previous, next), "jpeg-band-" + i);
            workers[i].start();
        }
        join(workers);
    }

    private static void join(Thread[] workers) {
        boolean interrupted = false;
        for (Thread worker : workers) {
            while (true) {
                try {
                    worker.join();
                    break;
                } catch (InterruptedException stopping) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
