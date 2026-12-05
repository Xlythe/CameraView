# CameraView reaches the decoder by reflection, by its class and method names.
-keep class com.xlythe.view.camera.jxl.JxlCodec {
    public static *** isAvailable();
    public static *** getInfo(byte[]);
    public static *** decode(byte[], int, boolean);
    public static *** decompress(byte[]);
    public static *** developLinearRaw(byte[], float[], int);
    public static *** developLinearRaw(byte[], float[], float[], int);
    public static *** developCfaRaw(java.util.List, int[], float[], int);
    public static *** developCfaRaw(java.util.List, int[], float[], float[], int);
    public static *** developLinearRaw(java.util.List, int[], float[], float[], float[], int);
    public static *** developCfaRaw(java.util.List, int[], float[], float[], float[], int);
    public static *** developLinearRaw(java.util.List, int[], float[], float[], float[], float[], int);
}
# The native library binds its methods by name.
-keepclasseswithmembernames class com.xlythe.view.camera.jxl.JxlCodec {
    native <methods>;
}
