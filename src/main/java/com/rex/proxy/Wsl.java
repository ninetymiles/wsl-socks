package com.rex.proxy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileInputStream;
import java.net.URI;
import java.util.Properties;

/**
 * WebSocket proxy server
 */
public class Wsl {

    private static final Logger sLogger = LoggerFactory.getLogger(Wsl.class);

    static final String ENV_CONFIG = "WSL_CONF";

    /**
     * Construct the server
     */
    public Wsl() {
        sLogger.trace("<init>");
    }

    // Start proxy server
    public WslServer server(Properties config) {
        WslServer server = new WslServer();
        WslServer.Configuration serverConf = new WslServer.Configuration();
        for (String name : config.stringPropertyNames()) {
            switch (name) {
            case "bindAddress":
                serverConf.bindAddress = config.getProperty(name);
                break;
            case "bindPort":
                serverConf.bindPort = Integer.parseInt(config.getProperty(name));
                break;
            case "ssl":
                serverConf.ssl = Boolean.parseBoolean(config.getProperty(name));
                break;
            case "sslCert":
                serverConf.sslCert = config.getProperty(name);
                break;
            case "sslKey":
                serverConf.sslKey = config.getProperty(name);
                break;
            case "sslKeyPassword":
                serverConf.sslKeyPassword = config.getProperty(name);
                break;
            case "proxyUid":
                serverConf.proxyUid = config.getProperty(name);
                break;
            case "proxyPath":
                serverConf.proxyPath = config.getProperty(name);
                break;
            case "serverIdleSeconds":
                serverConf.serverIdleSeconds = Integer.parseInt(config.getProperty(name));
                break;
            }
        }
        try {
            server.config(serverConf);
            server.start();
            return server;
        } catch (Throwable tr) {
            sLogger.error("Failed to start server - {}", tr.getClass().getSimpleName());
            sLogger.debug("Failed to start server", tr);
        }
        return null;
    }

    // Start proxy local
    public WslLocal local(Properties config) {
        WslLocal local = new WslLocal();
        WslLocal.Configuration localConf = new WslLocal.Configuration();
        for (String name : config.stringPropertyNames()) {
            switch (name) {
            case "bindAddress":
                localConf.bindAddress = config.getProperty(name);
                break;
            case "bindPort":
                localConf.bindPort = Integer.parseInt(config.getProperty(name));
                break;
            case "bindProtocol":
                localConf.bindProtocol = config.getProperty(name);
                break;
            case "authUser":
                localConf.authUser = config.getProperty(name);
                break;
            case "authPassword":
                localConf.authPassword = config.getProperty(name);
                break;
            case "proxyUri":
                localConf.proxyUri = URI.create(config.getProperty(name));
                break;
            case "proxyUid":
                localConf.proxyUid = config.getProperty(name);
                break;
            case "proxyCertVerify":
                localConf.proxyCertVerify = Boolean.parseBoolean(config.getProperty(name));
                break;
            case "poolMaxConnections":
                localConf.poolMaxConnections = Integer.parseInt(config.getProperty(name));
                break;
            case "poolIdleSeconds":
                localConf.poolIdleSeconds = Integer.parseInt(config.getProperty(name));
                break;
            }
        }
        try {
            local.config(localConf);
            local.start();
            return local;
        } catch (Throwable tr) {
            sLogger.error("Failed to start local - {}", tr.getClass().getSimpleName());
            sLogger.debug("Failed to start local", tr);
        }
        return null;
    }

    public static void main(String[] args) {
        Wsl wsl = new Wsl();
        String configFile = System.getProperty(ENV_CONFIG);
        if (System.getenv().containsKey(ENV_CONFIG)) {
            configFile = System.getenv(ENV_CONFIG);
        }

        configFile = parseConfigFile(args, configFile);
        if (configFile == null) {
            printHelp();
            return;
        }

        try {
            Properties config = new Properties();
            config.load(new FileInputStream(configFile));
            String mode = config.getProperty("mode");
            if ("server".equalsIgnoreCase(mode)) {
                sLogger.info("Run as server");
                wsl.server(config);
            } else if ("local".equalsIgnoreCase(mode)) {
                sLogger.info("Run as local");
                wsl.local(config);
            } else {
                sLogger.warn("Not specify mode");
            }
        } catch (Exception ex) {
            sLogger.warn("Failed to load config file {} - {}", configFile, ex.getClass().getSimpleName());
            sLogger.debug("Failed to load config file {}", configFile, ex);
            printHelp();
        }
    }

    /**
     * Parse the command line into the config file path.
     *
     * @return the config file path, or null when the process must print help instead of starting
     */
    static String parseConfigFile(String[] args, String defaultConfigFile) {
        String configFile = defaultConfigFile;
        for (int idx = 0; idx < args.length; idx++) {
            String key = args[idx];
            if ("-c".equals(key) || "--config".equals(key)) {
                if (idx + 1 >= args.length) {
                    sLogger.warn("Missing value for {}", key);
                    return null;
                }
                configFile = args[++idx];
            } else if ("-h".equals(key) || "--help".equals(key)) {
                return null;
            } else {
                sLogger.warn("Unknown option {}", key);
                return null;
            }
        }
        return configFile;
    }

    private static void printHelp() {
        System.out.println("Usage: WslSocks [options]");
        System.out.println("    -c | --config   Configuration file");
        System.out.println("    -h | --help     Help page");
    }
}
