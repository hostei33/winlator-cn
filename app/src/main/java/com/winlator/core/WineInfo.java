package com.winlator.core;

import android.content.Context;
import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;

import com.winlator.xenvironment.RootFS;

import java.io.File;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WineInfo implements Parcelable {
    public static final String MAIN_WINE_VERSION = "10.10";
    public static final WineInfo MAIN_WINE_INFO = new WineInfo(MAIN_WINE_VERSION);
    // 次级版本允许字母/数字/点（如 custom、staging、rc1），与上游一致。
    // 负向前瞻避免把 x86_64 等架构名误当成次级版本。
    private static final Pattern pattern = Pattern.compile(
        "^(wine|proton)-([0-9.]+)(?:-(?!(?:x86|x86_64|arm64ec)-?$)([a-z0-9.]+))?(?:-(x86_64|x86|arm64ec))?-?$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern versionLinePattern = Pattern.compile(
        "^\\s*(wine|proton)-([0-9.]+)(?:-(?!(?:x86_64|x86|arm64ec)(?:\\s|$))([a-z0-9.]+))?",
        Pattern.CASE_INSENSITIVE);
    public final String prefix;
    public final String version;
    public final String subversion;
    public final String path;
    public final String arch;
    public boolean generateWineprefix = false;

    public WineInfo(String version) {
        this.prefix = "wine";
        this.version = version;
        this.subversion = null;
        this.path = null;
        this.arch = null;
    }

    public WineInfo(String prefix, String version, String subversion, String path, String arch) {
        this.prefix = prefix;
        this.version = version;
        this.subversion = subversion != null && !subversion.isEmpty() ? subversion : null;
        this.path = path;
        this.arch = (arch == null || arch.isEmpty()) ? null : arch;
    }

    private WineInfo(Parcel in) {
        prefix = in.readString();
        version = in.readString();
        subversion = in.readString();
        path = in.readString();
        arch = in.readString();
    }

    public String identifier() {
        return prefix+"-"+fullVersion()+(this == MAIN_WINE_INFO ? "-custom" : "");
    }

    public String fullVersion() {
        return version+(subversion != null ? "-"+subversion : "")+(arch != null ? "-"+arch : "");
    }

    public String loaderName() {
        if (this == MAIN_WINE_INFO || path == null) return "wine";
        File wineBin64 = new File(path, "bin/wine64");
        return wineBin64.isFile() ? "wine64" : "wine";
    }

    @NonNull
    @Override
    public String toString() {
        return prefix.substring(0,1).toUpperCase()+prefix.substring(1)+" "+fullVersion()+(this == MAIN_WINE_INFO ? " (Custom)" : "");
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Parcelable.Creator<WineInfo> CREATOR = new Parcelable.Creator<WineInfo>() {
        public WineInfo createFromParcel(Parcel in) {
            return new WineInfo(in);
        }

        public WineInfo[] newArray(int size) {
            return new WineInfo[size];
        }
    };

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(prefix);
        dest.writeString(version);
        dest.writeString(subversion);
        dest.writeString(path);
        dest.writeString(arch);
    }

    @NonNull
    public static WineInfo fromIdentifier(Context context, String identifier) {
        if (identifier.equals(MAIN_WINE_INFO.identifier())) return MAIN_WINE_INFO;
        Matcher matcher = pattern.matcher(identifier);
        if (matcher.find()) {
            File installedWineDir = RootFS.find(context).getInstalledWineDir();
            String path = (new File(installedWineDir, identifier)).getPath();
            return new WineInfo(matcher.group(1), matcher.group(2), matcher.group(3), path, matcher.group(4));
        }
        else return MAIN_WINE_INFO;
    }

    public static WineInfo fromIdentifier(String identifier, String path) {
        if (identifier == null) return null;

        String trimmed = identifier.trim();
        Matcher matcher = pattern.matcher(trimmed);
        if (matcher.find()) {
            return new WineInfo(matcher.group(1), matcher.group(2), matcher.group(3), path, matcher.group(4));
        }

        // wine --version 的输出可能带发行版后缀（如 "wine-10.10 (Ubuntu ...)"），
        // 完整匹配失败时按开头解析版本，避免安装检测返回 null。
        Matcher loose = versionLinePattern.matcher(identifier);
        if (loose.find()) {
            return new WineInfo(loose.group(1).toLowerCase(Locale.ENGLISH), loose.group(2), loose.group(3), path, null);
        }
        return null;
    }

    public static boolean isMainWineVersion(String wineVersion) {
        return wineVersion == null ||wineVersion.equals(MAIN_WINE_INFO.identifier());
    }
}
