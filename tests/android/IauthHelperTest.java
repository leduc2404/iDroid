// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.nio.file.Path;

public class IauthHelperTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        IauthHelper.Spec rh = IauthHelper.specForLayout("roothide");
        IauthHelper.Spec rl = IauthHelper.specForLayout("rootless");
        check(rh.fileName.endsWith("_iphoneos-arm64e.deb"), "roothide must use arm64e deb");
        check(rl.fileName.endsWith("_iphoneos-arm64.deb"), "rootless must use arm64 deb");
        check(rh.sha256.length() == 64 && rl.sha256.length() == 64, "sha256 must be 64 hex chars");
        check(rh.url.startsWith("https://github.com/tiann/iauth/"), "url must point to tiann/iauth");
        boolean rejected = false;
        try {
            IauthHelper.specForLayout("invalid");
        } catch (IllegalArgumentException e) {
            rejected = true;
        }
        check(rejected, "invalid layout must be rejected");

        File root = new File("/tmp/idroid-root");
        Path jbRootless = IauthHelper.resolveJbRoot(root, "/var/jb");
        check(jbRootless != null && jbRootless.endsWith(new File("private/var/jb").toPath()),
                "rootless /var/jb normalizes to private/var/jb");
        Path jbRootHide = IauthHelper.resolveJbRoot(root, "/var/containers/Bundle/Application/.jbroot-ABC");
        check(jbRootHide != null
                        && jbRootHide.endsWith(new File("private/var/containers/Bundle/Application/.jbroot-ABC").toPath()),
                "roothide jbroot normalizes under private/var");
        check(IauthHelper.resolveJbRoot(root, "/var/../../etc/passwd") == null, "path escape rejected");
        check(IauthHelper.resolveJbRoot(root, "/var/../../../etc/passwd") == null, "root escape rejected");
        check(IauthHelper.resolveJbRoot(root, "relative/path") == null, "relative path rejected");
        check(IauthHelper.resolveJbRoot(root, "") == null, "empty path rejected");

        String statusInstalled =
                "Package: ellekit\n"
                        + "Status: install ok installed\n"
                        + "Version: 1.2\n\n"
                        + "Package: dev.idroid.ext.appleauth\n"
                        + "Status: install ok installed\n"
                        + "Version: 0.7.0\n";
        check("0.7.0".equals(IauthHelper.parseInstalledVersion(statusInstalled)), "parses installed version");
        check(IauthHelper.isOutdated("0.7.0"), "0.7.0 is outdated vs 0.8.0");
        check(!IauthHelper.isOutdated("0.8.0"), "0.8.0 is current");
        check(!IauthHelper.isOutdated("0.10.0"), "0.10.0 is newer than 0.8.0");

        String statusRemoved =
                "Package: dev.idroid.ext.appleauth\n"
                        + "Status: deinstall ok config-files\n"
                        + "Version: 0.8.0\n";
        check(IauthHelper.parseInstalledVersion(statusRemoved) == null, "removed stanza ignored");
        check(IauthHelper.parseInstalledVersion("") == null, "empty status ignored");
        check(IauthHelper.toHex(new byte[]{(byte) 0xab, 0x05}).equals("ab05"), "hex encoding");

        System.out.println("IauthHelperTest: PASS");
    }
}
