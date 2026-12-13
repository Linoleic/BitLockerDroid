/* Host-only shim for the JNI bridge's Android logging calls. */
#pragma once
#define __android_log_print(...) ((void)0)
