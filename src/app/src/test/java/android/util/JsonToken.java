package android.util;

/** JVM stand-in for the framework class (the unit-test android.jar only has stubs); see {@link JsonReader}. */
public enum JsonToken {
    BEGIN_ARRAY,
    END_ARRAY,
    BEGIN_OBJECT,
    END_OBJECT,
    NAME,
    STRING,
    NUMBER,
    BOOLEAN,
    NULL,
    END_DOCUMENT
}
