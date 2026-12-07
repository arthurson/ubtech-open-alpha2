# 保留 JNI 橋接名稱——原生 .so 依精確的 Java_... 符號查找它們
-keep class com.ubtechinc.alpha.hardware.** { *; }
-keep class com.ubtechinc.alpha.jni.** { *; }
# 1.1.7.3 2 麥克風頭部按鍵 JNI：libNativeClassJni.so 匯出
# Java_com_example_t01_nativeClass_*，並依名稱呼叫 onNativeCallback。
-keep class com.example.t01.** { *; }
# 1.1.7.3 官方串口 JNI（2 麥克風）：libserial_port_2mic.so 匯出
# Java_android_serialport_api_SerialPort_open/close。
-keep class android_serialport_api.** { *; }
