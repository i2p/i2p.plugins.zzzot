// ========================================================================
// Copyright 199-2004 Mort Bay Consulting Pty. Ltd.
// ------------------------------------------------------------------------
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at 
// http://www.apache.org/licenses/LICENSE-2.0
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
// ========================================================================

package net.i2p.zzzot;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;

import javax.servlet.ServletConfig;
import javax.servlet.ServletException;
import javax.servlet.UnavailableException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import net.i2p.I2PAppContext;
import net.i2p.data.Base32;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKeyFile;
import net.i2p.i2ptunnel.TunnelController;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.util.Log;


/**
 * Based on DefaultServlet from Jetty 6.1.26, heavily simplified
 * and modified to remove all dependencies on Jetty libs.
 *
 * Supports HEAD and GET only, for resources from the .war and local files.
 * Supports files and resource only.
 * Supports MIME types with local overrides and additions.
 * Supports Last-Modified.
 * Supports single request ranges.
 *
 * Does not support directories or "welcome files".
 * Does not support gzip.
 * Does not support multiple request ranges.
 * Does not cache.
 *
 * POST returns 405.
 * Directories return 403.
 * Jar resources are sent with a long cache directive.
 *
 * ------------------------------------------------------------ 
 *
 * The default servlet.                                                 
 * This servlet, normally mapped to /, provides the handling for static 
 * content, OPTION and TRACE methods for the context.                   
 * The following initParameters are supported, these can be set
 * on the servlet itself:
 * <PRE>                                                                      
 *
 *  resourceBase      Set to replace the context resource base

 *  warBase      Path allowed for resource in war
 * 
 * </PRE>
 *
 *
 * @author Greg Wilkins (gregw)
 * @author Nigel Canonizado
 *                                                                    
 * @since 0.21.0
 */
public class ZzzOTServlet extends BasicServlet {
    private TunnelController _tunnel;
    private final ZzzOT _zzzot;
    private static volatile ZzzOTServlet _servlet;
    private static String _sitename;
    private static boolean _showfooter;
    private static String _footertext;
    private static boolean _fullScrape;
    private final boolean _enableUDP;
    private final int _udpPort;
    private UDPHandler _udp;
    private String _b32;

    private static final String NAME = "ZzzOT";
    private static final String DEFAULT_SITENAME = "ZZZOT";
    private static final String PROP_SITENAME = "sitename";
    private static final String VERSION = ZzzOTController.VERSION;
    private static final String DEFAULT_SHOWFOOTER = "true";
    private static final String PROP_SHOWFOOTER = "showfooter";
    private static final String DEFAULT_FOOTERTEXT = "Running <a href=\"http://git.idk.i2p/i2p-hackers/i2p.plugins.zzzot\" target=\"_blank\">ZZZOT</a> " + VERSION;
    private static final String PROP_FOOTERTEXT = "footertext";
    private static final String PROP_FULLSCRAPE = "allowFullScrape";
    private static final String DEFAULT_FULLSCRAPE = "false";
    private static final String PROP_UDP = "udp";
    private static final String DEFAULT_UDP = "false";
    private static final String PROP_UDP_PORT = "udp";
    private static final int DEFAULT_UDP_PORT = 6969;
    private static final String CONFIG_FILE = "zzzot.config";

    public ZzzOTServlet() {
        super();
        File cfile = new File(_context.getAppDir(), "plugins/zzzot/" + CONFIG_FILE);
        Properties props = new Properties();
        if (cfile.exists()) {
            try {
                DataHelper.loadProps(props, cfile);
            } catch (IOException ioe) {
                _log.error("Failed loading zzzot config from " + cfile, ioe);
            }
        } else {
            if (_log.shouldLog(Log.WARN))
                _log.warn("No config file " + cfile);
        }
        _zzzot = new ZzzOT(_context, props);
        _sitename = props.getProperty(PROP_SITENAME, DEFAULT_SITENAME);
        _showfooter = Boolean.parseBoolean(props.getProperty(PROP_SHOWFOOTER, DEFAULT_SHOWFOOTER));
        _footertext = props.getProperty(PROP_FOOTERTEXT, DEFAULT_FOOTERTEXT);
        _fullScrape = Boolean.parseBoolean(props.getProperty(PROP_FULLSCRAPE, DEFAULT_FULLSCRAPE));
        _enableUDP = Boolean.parseBoolean(props.getProperty(PROP_UDP, DEFAULT_UDP));
        int p = DEFAULT_UDP_PORT;
        String port = props.getProperty(PROP_UDP_PORT);
        if (port != null) {
            try {
                p = Integer.parseInt(port);
            } catch (NumberFormatException nfe) {}
        }
        _udpPort = p;
    }
    
    @Override
    public void init(ServletConfig cfg) throws ServletException {
        super.init(cfg);
        _servlet = this;

        File pluginDir = new File(_context.getAppDir(), "plugins/zzzot");
        if (!pluginDir.exists())
            throw new IllegalArgumentException("Plugin directory " + pluginDir.getAbsolutePath() + " does not exist");

        // We create the private key file in advance, so that we can
        // create the help.html file from the templates
        // without waiting for i2ptunnel to create it AND build the tunnels before returning.
        Destination dest = null;
/*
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
*/
        startI2PTunnel(pluginDir, dest);

        _zzzot.start();
        // requires I2P 0.9.66 (2.9.0)
        if (_enableUDP) {
            _udp = new UDPHandler(_context, _tunnel.getTunnel(), _zzzot, _udpPort);
            _udp.start();
        }
    }

    @Override
    public void destroy() {
        stopI2PTunnel();
        if (_udp != null)
            _udp.stop();
        _zzzot.stop();
        super.destroy();
    }

    private void startI2PTunnel(File pluginDir, Destination dest) {
        File i2ptunnelConfig = new File(pluginDir, "i2ptunnel.config");
        Properties i2ptunnelProps = new Properties();
        try {
            DataHelper.loadProps(i2ptunnelProps, i2ptunnelConfig);
        } catch (IOException ioe) {
            _log.error("Cannot open " + i2ptunnelConfig.getAbsolutePath() + ' ' + ioe);
            throw new IllegalArgumentException("Cannot open " + i2ptunnelConfig.getAbsolutePath() + ' ' + ioe);
        }
        String p = i2ptunnelProps.getProperty("tunnel.0.option.i2cp.leaseSetEncType");
        if (p == null || p.equals("4,0") || p.equals("4"))
            i2ptunnelProps.setProperty("tunnel.0.option.i2cp.leaseSetEncType", "6,4");
        TunnelController tun = new TunnelController(i2ptunnelProps, "tunnel.0.");
        if (dest == null) {
            // start in foreground so we can get the destination
            tun.startTunnel();
            _b32 = tun.getMyDestHashBase32();
            List msgs = tun.clearMessages();
            for (Object s : msgs) {
                 _log.logAlways(Log.INFO, "NOTICE: ZzzOT Tunnel message: " + s);
            }
        } else {
            _b32 = dest.calculateHash().toBase32();
            tun.startTunnelBackground();
        }
        _tunnel = tun;
    }

    private void stopI2PTunnel() {
        if (_tunnel == null)
            return;
        try {
            _tunnel.destroyTunnel();
        } catch (Throwable t) {
            _log.error("ZzzOT tunnel stop failed", t);
            throw new IllegalArgumentException("Tunnel stop failed " + t);
        }
        _tunnel = null;
    }



    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
        throws ServletException, IOException
    {
        response.sendError(405);
    }




    /**
     *  @return null if not running
     */
    public static Torrents getTorrents() {
        if (_servlet == null)
            return null;
        return _servlet._zzzot.getTorrents();
    }

    /**
     *  @return announces per minute, 0 if not running
     *  @since 0.20.0
     */
    public static double getAnnounceRate() {
        RateStat rs = I2PAppContext.getGlobalContext().statManager().getRate("plugin.zzzot.announces");
        if (rs == null)
            return 0;
        Rate r = rs.getRate(5*60*1000);
        if (r == null)
            return 0;
        return r.getAvgOrLifetimeAvg();
    }

    /**
     *  @return announces per minute, 0 if not running or UDP not enabled
     *  @since 0.20.0
     */
    public static double getUDPAnnounceRate() {
        RateStat rs = I2PAppContext.getGlobalContext().statManager().getRate("plugin.zzzot.announces.udp");
        if (rs == null)
            return 0;
        Rate r = rs.getRate(5*60*1000);
        if (r == null)
            return 0;
        return r.getAvgOrLifetimeAvg();
    }

    /**
     *  @return false if not running
     *  @since 0.20.0
     */
    public static boolean isUDPEnabled() {
        if (_servlet == null)
            return false;
        return _servlet.getUDPEnabled();
    }

    /**
     *  @return false if not running
     *  @since 0.20.0
     */
    private boolean getUDPEnabled() {
        return _enableUDP;
    }

    /**
     *  @return 0 if not running
     *  @since 0.20.0
     */
    public static int udpPort() {
        if (_servlet == null)
            return 0;
        return _servlet.getUDPPort();
    }

    /**
     *  @since 0.20.0
     */
    public int getUDPPort() {
        return _udpPort;
    }

    /**
     *  @return null if not running
     *  @since 0.20.0
     */
    public static String b32() {
        if (_servlet == null)
            return null;
        return _servlet.getB32();
    }
    /**
     *  @since 0.20.0
     */
    public String getB32() {
        return _b32;
    }

    /** @since 0.17.0 */
    public static String getSiteName() {
        return _sitename;
    }

    /** @since 0.17.0 */
    public static String getVersion() {
        return VERSION;
    }

    /** @since 0.17.0 */
    public static boolean shouldShowFooter() {
        return _showfooter;
    }

    /** @since 0.17.0 */
    public static String footerText() {
        return _footertext;
    }

    /** @since 0.19.0 */
    public static boolean allowFullScrape() {
        return _fullScrape;
    }

}
