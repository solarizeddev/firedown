package kotlin.annotations.jvm;
import java.lang.annotation.*;
@Retention(RetentionPolicy.CLASS)
public @interface UnderMigration { MigrationStatus status(); }
