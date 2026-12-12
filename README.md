# WSL Socks Proxy

![Java CI](https://github.com/ninetymiles/wsl-socks/workflows/Java%20CI/badge.svg)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](http://www.apache.org/licenses/LICENSE-2.0)

A socks proxy, tunnel traffics by secured websocket (WebSocket over TLS), help bypass firewall.

## Table of Contents

- [Background](#background)
- [Usage](#usage)
	- [Local](#wsl-local)
	- [Server](#wsl-server)
- [License](#license)

## Background

In some network environment, the network traffics was restricted, only allows HTTP and HTTPS traffics.

WebSocket is a HTTP based transmission protocol, widely used by HTML5 applications, easy to transfer text message and binary messages, support deploy with HTTPS protocol to enhance the security. Suitable for implement tunnel proxy to access internet.

WSL stand for WansonglingTunnel in HangZhou, it is the shortest way escaping from the traffic jam around WestLake to get the free FuxingBridge, it used to be my daily route to the office.

## Usage

### Wsl-Local

A standard socks5 server, forward all the socks data in websocket protocol to wsl-server.

#### Configuration

> java Wsl -c wsl-local.properties

```
mode=local
bindAddress=0.0.0.0
bindPort=1080
proxyUri=ws://wsl_server_address:9777
```

If you need auth socks5, add the following properties to enable it.

```
authUser=user
authPassword=password
```

If you need a simple standalone socks5 proxy, remove the 'proxyUri' property.

When 'proxyUri' is configured, only the SOCKS5 CONNECT command is supported. BIND and UDP ASSOCIATE return COMMAND_UNSUPPORTED and the connection is closed.

#### WebSocket connection pool

The local proxy reuses WebSocket tunnels through one global connection pool.
A pooled tunnel can serve any target, so a new request reuses an idle tunnel when possible.

```
poolIdleSeconds=900
```

`poolIdleSeconds` closes a tunnel that is not used for this long, default 900, `0` disables it.

When a request finishes, the local proxy sends `{"type":"request","action":"disconnect"}` to close the target connection and returns the tunnel to the pool.

#### HTTP Proxy

Since v1.5, also can support http proxy mode, add 'bindProtocol=http' into config file to specify local inbound protocol, default 'bindProtocol=socks'.

```
mode=local
bindAddress=0.0.0.0
bindPort=3128
bindProtocol=http
proxyUri=ws://wsl_server_address:9777
```

#### Launch from docker

```
docker pull ninetymiles/wsl-socks:1.5
docker run -d \
    -p 1080:1080 \
    -v PATH_TO_CONFIG:/etc/wsl-socks \
    --env WSL_CONF=/etc/wsl-socks/local.properties \
    --name wsl-socks \
    ninetymiles/wsl-socks:1.5
```

#### Launch from command-line script

Pre-build package provide a script launch_local.sh can run on \*NIX device directly.

> ./launch_local.sh &

### Wsl-Server

A standard websocket server, tunnel all the binary websocket frames to internet, works as a proxy.

#### Launch

Pre-build package also provide a shell script launch_server.sh to run on \*NIX device.

> ./launch_server.sh &

#### Configuration

> java Wsl -c wsl-server.properties

```
mode=server
bindAddress=0.0.0.0
bindPort=9777
```

#### IPv6 only deployment

The default `bindAddress=0.0.0.0` only listens on IPv4. To accept IPv6 clients, bind an IPv6 address explicitly:

```
bindAddress=::
bindPort=9777
```

Then point the local config at that endpoint, either with an IPv6 literal or with a host name that has an AAAA record:

```
proxyUri=ws://[2001:db8::1]:9777
```

Two constraints to keep in mind:

- The local side does not send a TLS SNI for an IP literal (RFC 6066 does not allow IP addresses in SNI). Use a host name if the server selects certificates or routes by SNI.
- Target addresses are resolved by the server, not by the local side. A server with IPv6 connectivity only cannot reach IPv4-only targets; such requests end with `406` on the HTTP inbound or a SOCKS5 `FAILURE`. Provide NAT64/DNS64, a dual-stack server, or a target that has an AAAA record.

Binding `::` accepts IPv4 clients only when the operating system allows IPv4-mapped addresses (`IPV6_V6ONLY`); when in doubt, bind a specific address.

#### Basic SSL support

Deploy WslServer with SSL support can secure the connection, just need set property 'ssl' to true. Default will auto generate self-signed certificate for SSL handshake.

```
ssl=true
```

After enable SSL for server, be sure upgrade the schema to 'wss' in local config 'proxyUri', and if use self-signed certificate, set local config 'proxyCertVerify' to false, or else the HTTPS connection will always failed by certificate not trusted.

```
proxyUri=wss://address:9777
proxyCertVerify=false
```

#### Advanced SSL support

If you want to specify the certificate and private key, set with properties 'sslCert' and 'sslKey'.

The certificate file should store in PEM format, and the key file should convert to PKCS8 format. For encrypted private key, set the password by property 'sslKeyPassword'.

```
ssl=true
sslCert=proxy.cert.pem
sslKey=proxy.key.pem
sslKeyPassword=PASSWORD
```

If your server have a domain and a well trusted certificate (e.g. Issued by LetsEncrypt), you can remove 'proxyCertVerify' from local config or set it to 'true'. Verifying the server certificate is the default.

#### Authenticate

If you need auth the connection, specify the same 'proxyUid' in both server config and local config. Use [Online Generator](https://www.uuidgenerator.net/) to generate a random one.

```
proxyUid=UUID
```

#### WebSocket handshake path

Default will upgrade all http requests to websocket, if want to filter some of it, specify the path with property 'proxyPath'.

If the path not match, server will send HTTP response '404 Not Found'.

```
proxyPath=/wsl
```

#### Deploy with Nginx

If firewall only allow access port 443, and already running a https service, e.g. nginx, we can config 'location' filter to forward traffics from port 443 to wsl-server port.

```
server {
    listen       443 ssl;
    ...
    location /wsl {
        proxy_redirect        off;
        proxy_pass            http://127.0.0.1:9777;
        proxy_http_version    1.1;
        proxy_set_header      Upgrade        $http_upgrade;
        proxy_set_header      Connection     "upgrade";
        proxy_set_header      Host           $http_host;
    }
}
```

Remember config wsl-server in ws mode by set property 'ssl=false'. Nginx already handle TLS, only forward plain connection to wsl-server.

And if specify 'proxyPath' in wsl-server, nginx must config with the same filter path.

## Build TAR image

```
$ gradle distTar -Pversion=1.0.0
```

## Build docker image

Build for single platform

```
$ docker build \
    --build-arg VER=1.0.0 \
    -t wsl-socks \
    .
```

## License

Wsl-Socks is distributed under the terms of the Apache License (Version 2.0).
