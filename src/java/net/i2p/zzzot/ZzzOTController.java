package net.i2p.zzzot;
/*
 *  Copyright 2010 zzz (zzz@mail.i2p)
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ConcurrentMap;

import net.i2p.CoreVersion;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import static net.i2p.app.ClientAppState.*;
import net.i2p.apps.systray.UrlLauncher;
import net.i2p.data.Base32;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKeyFile;
import net.i2p.i2ptunnel.TunnelController;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.util.FileUtil;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.VersionComparator;

import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.resource.ResourceFactory;
import org.eclipse.jetty.xml.XmlConfiguration;

/**
 * This handles the starting and stopping of an eepsite tunnel and jetty
 * from a single static class so it can be called via clients.config.
 *
 * This makes installation of a new eepsite a turnkey operation -
 * the user is not required to configure a new tunnel in i2ptunnel manually.
 *
 * Usage: ZzzOTController -d $PLUGIN [start|stop]
 *
 * @author zzz
 */
public class ZzzOTController implements ClientApp {
    private final I2PAppContext _context;
    private final Log _log;
    private final String[] _args;
    private final ClientAppManager _mgr;
    private Server _server;

    private ClientAppState _state = UNINITIALIZED;

    private static final String NAME = "ZzzOT";
    private static final String VERSION = "0.21.0-beta1";
    private static final String BACKUP_SUFFIX = ".jetty9";
    private static final String[] xmlFiles = {
        "jetty.xml", "contexts/base-context.xml",
        "etc/realm.properties", "etc/webdefault.xml" };

    /**
     *  @since 0.12.0
     */
    public ZzzOTController(I2PAppContext ctx, ClientAppManager mgr, String args[]) {
        _context = ctx;
        _log = ctx.logManager().getLog(ZzzOTController.class);
        _mgr = mgr;
        _args = args;
        _state = INITIALIZED;
    }

    /**
     *  No longer supported, as we now need the ClientAppManager for the webapp to find us
     */
    public synchronized static void main(String args[]) {
        throw new UnsupportedOperationException("Must use ClientApp interface");
    }

    /**
     *  @param args ignored
     */
    private void start(String args[]) {
        //File pluginDir = new File(args[1]);
        File pluginDir = new File(_context.getAppDir(), "plugins/zzzot");
        if (!pluginDir.exists())
            throw new IllegalArgumentException("Plugin directory " + pluginDir.getAbsolutePath() + " does not exist");

        // We create the private key file in advance, so that we can
        // create the help.html file from the templates
        // without waiting for i2ptunnel to create it AND build the tunnels before returning.
        Destination dest = null;
        File key = new File(pluginDir, "eepPriv.dat");
        if (!key.exists()) {
            PrivateKeyFile pkf = new PrivateKeyFile(new File(pluginDir, "eepPriv.dat"));
            try {
                dest = pkf.createIfAbsent();
            } catch (Exception e) {
                _log.error("Unable to create " + key.getAbsolutePath() + ' ' + e);
                throw new IllegalArgumentException("Unable to create " + key.getAbsolutePath() + ' ' + e);
            }
            _log.logAlways(Log.INFO, "NOTICE: ZzzOT: New eepsite keys created in " + key.getAbsolutePath());
            _log.logAlways(Log.INFO, "NOTICE: ZzzOT: You should back up this file!");
            String b32 = Base32.encode(dest.calculateHash().getData()) + ".b32.i2p";
            String b64 = dest.toBase64();
            _log.logAlways(Log.INFO, "NOTICE: ZzzOT: Your base 32 address is " + b32);
            _log.logAlways(Log.INFO, "NOTICE: ZzzOT: Your base 64 address is " + b64);
        }
        startJetty(pluginDir, dest);
        // i2ptunnel and zzzot start moved to ZzzOTServlet
    }

    private void startJetty(File pluginDir, Destination dest) {
        if (_server != null)
            throw new IllegalArgumentException("Jetty already running!");
        migrateJettyXML(pluginDir);
        File tmpdir = new File(_context.getTempDir().getAbsolutePath(), "/zzzot-work");
        tmpdir.mkdir();
        File jettyXml = new File(pluginDir, "jetty.xml");
        try {
            XmlConfiguration xmlc = new XmlConfiguration(ResourceFactory.root().newResource(jettyXml.toURI().toURL()));
            Server serv = (Server) xmlc.configure();
            //HttpContext[] hcs = serv.getContexts();
            //for (int i = 0; i < hcs.length; i++)
            //     hcs[i].setTempDirectory(tmpdir);
            serv.start();
            _server = serv;
        } catch (Throwable t) {
            _log.error("ZzzOT jetty start failed", t);
            throw new IllegalArgumentException("Jetty start failed " + t);
        }
        if (dest != null)
            launchHelp(pluginDir, dest);
    }

    private void stop() {
        stopJetty();
    }

    private void stopJetty() {
        if (_server == null)
            return;
        try {
            _server.stop();
        } catch (Throwable t) {
            _log.error("ZzzOT jetty stop failed", t);
            throw new IllegalArgumentException("Jetty stop failed " + t);
        }
        _server = null;
    }

    /**
     *  Migate the jetty configuration files.
     *  Save old jetty.xml if moving from jetty 5 to jetty 6
     */
    private void migrateJettyXML(File pluginDir) {
        // contexts dir does not exist in Jetty 5
        File file = new File(pluginDir, "contexts");
        file.mkdir();
        file = new File(pluginDir, "etc");
        file.mkdir();
        file = new File(pluginDir, "jetty.xml");
        if (!shouldMigrate(file))
            return;
        for (int i = 0; i < xmlFiles.length; i++) {
            backupAndMigrateFile(pluginDir, xmlFiles[i]);
        }
        file = new File(pluginDir, "eepsite/tmp");
        file.mkdir();
        file = new File(pluginDir, "contexts/cgi-context.xml");
        if (file.exists()) {
            File to = new File(file.getAbsolutePath() + BACKUP_SUFFIX);
            FileUtil.rename(file, to);
        }
        _log.logAlways(Log.WARN, "ZzzOT Jetty XML files migrated from Jetty 9 to Jetty 12. Jetty 9 files backed up with a .jetty9 suffix. Any custom changes must be applied manually.");
    }

    /**
     *  @return should we copy over all the files, based on the contents of this one
     *  @since 0.10 (Jetty 7)
     */
    private static boolean shouldMigrate(File f) {
        String xml = FileUtil.readTextFile(f.getAbsolutePath(), 400, true);
        if (xml == null)
            return true;
        return xml.contains("class=\"org.eclipse.jetty.deploy.providers.WebAppProvider\"");
    }

    /**
     *  Backup a file and migrate new XML
     *  @return success
     *  @since Jetty 7
     */
    private boolean backupAndMigrateFile(File toDir, String filename) {
        File to = new File(toDir, filename);
        boolean rv = backupFile(to);
        boolean rv2 = migrateJettyFile(toDir, filename);
        return rv && rv2;
    }

    /**
     *  Backup a file
     *  @return success
     *  @since Jetty 7
     */
    private static boolean backupFile(File from) {
        if (!from.exists())
            return true;
        File to = new File(from.getAbsolutePath() + BACKUP_SUFFIX);
        if (to.exists())
            to = new File(to.getAbsolutePath() + "." + System.currentTimeMillis());
        boolean rv = FileUtil.copy(from, to, false, true);
        if (rv)
            System.err.println("Backed up file " + from + " to " + to);
        else
            System.err.println("WARNING: Failed to back up file " + from + " to " + to);
        return rv;
    }

    /**
     *  Migrate a single jetty config file, replacing $PLUGIN as we copy it.
     */
    private boolean migrateJettyFile(File pluginDir, String name) {
        File templateDir = new File(pluginDir, "templates");
        File fileTmpl = new File(templateDir, name);
        File outFile = new File(pluginDir, name);
        FileOutputStream os = null;
        try {
            String props = FileUtil.readTextFile(fileTmpl.getAbsolutePath(), 600, true);
            if (props == null)
                throw new IOException(fileTmpl.getAbsolutePath() + " open failed");
            props = props.replace("$PLUGIN", pluginDir.getAbsolutePath());
            os = new FileOutputStream(outFile);
            os.write(props.getBytes("UTF-8"));
            return true;
        } catch (IOException ioe) {
            _log.error(outFile + " migrate failed", ioe);
            return false;
        } finally {
            if (os != null) try { os.close(); } catch (IOException ioe) {}
        }
    }

    /** put the directory, base32, and base64 info in the help.html file and launch a browser window to display it */
    private void launchHelp(File pluginDir, Destination dest) {
        File fileTmpl = new File(pluginDir, "templates/help.html");
        File outFile = new File(pluginDir, "eepsite/docroot/help.html");
        File index_in = new File(pluginDir, "templates/index.html");
        File index_out = new File(pluginDir, "eepsite/docroot/index.html");
        String b32 = Base32.encode(dest.calculateHash().getData()) + ".b32.i2p";
        String b64 = dest.toBase64();
        try {
            // help.html
            String html = FileUtil.readTextFile(fileTmpl.getAbsolutePath(), 500, true);
            if (html == null)
                throw new IOException(fileTmpl.getAbsolutePath() + " open failed");
            // replace $HOME in path
            String home = System.getProperty("user.home");
            String pdir = pluginDir.getAbsolutePath();
            if (pdir.startsWith(home)) {
                pdir = "$HOME" + pdir.substring(home.length());
                // only warn about username in help if we haven't replaced it with $HOME
                html = html.replace("<p class=\"warn\" id=\"docroot\">", "<p id=\"docroot\">");
                html = html.replace("<br><span class=\"emphasis\"><b>You should probably move it outside of the document root " +
                                    "before you announce your eepsite as it may contain your username.</b></span>", "");
            }
            html = html.replace("$PLUGIN", pdir);
            html = html.replace("$B32", b32);
            html = html.replace("$B64", b64);
            html = html.replace("$VERSION", VERSION);
            String bdir = _context.getBaseDir().getAbsolutePath();
            if (bdir.startsWith(home))
                bdir = "$HOME" + bdir.substring(home.length());
            html = html.replace("$I2P", bdir);
            FileOutputStream os = new FileOutputStream(outFile);
            os.write(html.getBytes("UTF-8"));
            os.close();
            // index.html
            String html2 = FileUtil.readTextFile(index_in.getAbsolutePath(), 50, true);
            if (html2 == null)
                throw new IOException(fileTmpl.getAbsolutePath() + " open failed");
            html2 = html2.replace("$B32", b32);
            FileOutputStream os2 = new FileOutputStream(index_out);
            os2.write(html2.getBytes("UTF-8"));
            os2.close();
            Thread t = new I2PAppThread(new Launcher(), "ZzzOTHelp", true);
            t.start();
        } catch (IOException ioe) {
            _log.error("ZzzOT help launch failed", ioe);
        }
    }

    private static class Launcher implements Runnable {
        public void run() {
            UrlLauncher.main(new String[] { "http://127.0.0.1:7662/help.html" } );
        }
    }

    /////// ClientApp methods

    /** @since 0.12.0 */
    public synchronized void startup() {
        if (_mgr != null) {
            // this is really ugly, but thru 0.9.16,
            // stopping a ClientApp plugin with $PLUGIN in the args fails,
            // and it tries to start a second one instead.
            // Find the first one and stop it.
            ClientApp z = _mgr.getRegisteredApp(NAME);
            if (z != null) {
                if (VersionComparator.comp(CoreVersion.VERSION, "0.9.17") < 0) {
                    ZzzOTController ctrlr = (ZzzOTController) z;
                    _log.warn("Got start when another zzzot running, stopping him instead");
                    ctrlr.shutdown(null);
                } else {
                    _log.error("ZzzOT already running");
                }
                changeState(START_FAILED);
                return;
            }
        }
        if (_state != STOPPED && _state != INITIALIZED && _state != START_FAILED) {
            _log.error("Start while state = " + _state);
            return;
        }
        changeState(STARTING);
        try {
            start(_args);
            changeState(RUNNING);
            if (_mgr != null)
                _mgr.register(this);
        } catch (Exception e) {
            changeState(START_FAILED, "Start failed", e);
        }
    }

    /** @since 0.12.0 */
    public synchronized void shutdown(String[] args) {
        if (_state == STOPPED)
            return;
        changeState(STOPPING);
        if (_mgr != null)
            _mgr.unregister(this);
        stop();
        changeState(STOPPED);
    }

    /** @since 0.12.0 */
    public ClientAppState getState() {
        return _state;
    }

    /** @since 0.12.0 */
    public String getName() {
        return NAME;
    }

    /** @since 0.12.0 */
    public String getDisplayName() {
        return NAME;
    }

    /////// end ClientApp methods

    /** @since 0.12.0 */
    private synchronized void changeState(ClientAppState state) {
        _state = state;
        if (_mgr != null)
            _mgr.notify(this, state, null, null);
    }

    /** @since 0.12.0 */
    private synchronized void changeState(ClientAppState state, String msg, Exception e) {
        _state = state;
        if (_mgr != null)
            _mgr.notify(this, state, msg, e);
    }
}
