package com.yg.capturejpg;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

/**
 * 最早执行的组件，只做一件事：初始化启动日志。
 *
 * 历史说明：这里曾经负责「预热辅助 dex」以配合 Shizuku provider，
 * Shizuku 相关功能已整体移除，现在只保留日志初始化。
 */
public class EarlyInit extends ContentProvider {

    @Override
    public boolean onCreate() {
        try {
            com.yg.capturejpg.core.StartupLog.INSTANCE.init(getContext());
            com.yg.capturejpg.core.StartupLog.INSTANCE.mark("EarlyInit.onCreate");
        } catch (Throwable ignored) {
        }
        return true;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection,
                                String[] selectionArgs) { return 0; }
}
