/*
 * Copyright (c) 2025, 2026 Contributors to the Eclipse Foundation.
 * Copyright (c) 2017, 2018 Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2015 AsyncHttpClient Project. All rights reserved.
 *
 * This program is licensed to you under the Apache License Version 2.0,
 * and you may not use this file except in compliance with the Apache License Version 2.0.
 * You may obtain a copy of the Apache License Version 2.0 at
 *     http://www.apache.org/licenses/LICENSE-2.0.
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the Apache License Version 2.0 is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the Apache License Version 2.0 for the specific language governing permissions and limitations there under.
 */

package com.ning.http.client.async;

import com.ning.http.client.AsyncHttpClient;
import com.ning.http.client.AsyncHttpClientConfig;
import com.ning.http.client.ProxyServer;
import com.ning.http.client.Realm;
import com.ning.http.client.Request;
import com.ning.http.client.RequestBuilder;
import com.ning.http.client.Response;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.UnknownHostException;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

public abstract class NtlmHttpProxyToHttpsTest extends AbstractBasicTest {
  private static final String NTLM_TYPE1_MSG = "NTLM TlRMTVNTUAABAAAAAYIIogAAAAAoAAAAAAAAACgAAAAFASgKAAAADw==";
  private static final String NTLM_TYPE2_MSG = "NTLM TlRMTVNTUAACAAAAAAAAACgAAAABggAAU3J2Tm9uY2UAAAAAAAAAAA==";
  private static final String NTLM_TYPE3_MSG = "NTLM TlRMTVNTUAADAAAAGAAYAEgAAAAYABgAYAAAABQAFAB4AAAADAAMAIwAAAASABIAmAAAAAAAAACqAAAAAYIAAgUBKAoAAAAPrYfKbe/jRoW5xDxHeoxC1gBmfWiS5+iX4OAN4xBKG/IFPwfH3agtPEia6YnhsADTVQBSAFMAQQAtAE0ASQBOAE8AUgBaAGEAcABoAG8AZABMAGkAZwBoAHQAQwBpAHQAeQA=";

  // NTLM handshake progress of the proxy, reset before each test method.
  private final AtomicInteger state = new AtomicInteger(1);
  private final AtomicBoolean authComplete = new AtomicBoolean(false);

  private Server server2;

  @BeforeMethod(alwaysRun = true)
  public void resetProxyState() {
    state.set(1);
    authComplete.set(false);
  }

  @AfterClass(alwaysRun = true)
  public void tearDownGlobal() throws Exception {
    server.stop();
    server2.stop();
  }

  @BeforeClass(alwaysRun = true)
  public void setUpGlobal() throws Exception {
    // HTTP Proxy Server
    server = new Server();
    // HTTPS Server
    server2 = new Server();

    port1 = findFreePort();
    port2 = findFreePort();

    // Proxy Server configuration
    ServerConnector listener = new ServerConnector(server);
    listener.setHost("127.0.0.1");
    listener.setPort(port1);
    server.addConnector(listener);
    server.setHandler(configureHandler());
    server.start();

    // HTTPS Server
    HttpConfiguration https_config = new HttpConfiguration();
    https_config.setSecureScheme("https");
    https_config.setSecurePort(port2);
    https_config.setOutputBufferSize(32768);

    SecureRequestCustomizer src = new SecureRequestCustomizer();
    src.setStsMaxAge(2000);
    src.setStsIncludeSubDomains(true);
    https_config.addCustomizer(src);

    ClassLoader cl = getClass().getClassLoader();
    final SslContextFactory.Server sslContextFactory = new SslContextFactory.Server();
    URL cacertsUrl = cl.getResource("ssltest-cacerts.jks");
    String trustStoreFile = new File(cacertsUrl.toURI()).getAbsolutePath();
    sslContextFactory.setTrustStorePath(trustStoreFile);
    sslContextFactory.setTrustStorePassword("changeit");
    sslContextFactory.setTrustStoreType("JKS");

    log.info("SSL certs path: {}", trustStoreFile);

    URL keystoreUrl = cl.getResource("ssltest-keystore.jks");
    String keyStoreFile = new File(keystoreUrl.toURI()).getAbsolutePath();
    sslContextFactory.setKeyStorePath(keyStoreFile);
    sslContextFactory.setKeyStorePassword("changeit");
    sslContextFactory.setKeyStoreType("JKS");

    log.info("SSL keystore path: {}", keyStoreFile);

    ServerConnector connector = new ServerConnector(server2,
            new SslConnectionFactory(sslContextFactory, HttpVersion.HTTP_1_1.asString()),
                new HttpConnectionFactory(https_config));
    connector.setHost("127.0.0.1");
    connector.setPort(port2);

    server2.addConnector(connector);
    server2.setHandler(new EchoHandler());
    server2.start();
    log.info("Local Proxy Server (" + port1 + "), HTTPS Server (" + port2 + ") started successfully");
  }

  @Override
  public Handler.Abstract configureHandler() throws Exception {
    return new org.eclipse.jetty.server.handler.ConnectHandler(new EchoHandler()) {
      @Override
      public boolean handle(org.eclipse.jetty.server.Request request, org.eclipse.jetty.server.Response response,
                            Callback callback) throws Exception {
        if (authComplete.get() && HttpMethod.GET.is(request.getMethod())) {
          // The NTLM handshake is done: let the wrapped EchoHandler answer and complete the callback.
          return super.handle(request, response, callback);
        }

        final String authorization = request.getHeaders().get(HttpHeader.PROXY_AUTHORIZATION);

        switch (state.getAndIncrement()) {

          case 1:
            if (NTLM_TYPE1_MSG.equals(authorization)) {
              response.getHeaders().put(HttpHeader.PROXY_AUTHENTICATE, NTLM_TYPE2_MSG);
              sendEmptyResponse(response, callback, HttpStatus.PROXY_AUTHENTICATION_REQUIRED_407);
              return true;
            }
            break;

          case 2:
            if (HttpMethod.CONNECT.is(request.getMethod()) && NTLM_TYPE3_MSG.equals(authorization)) {
              authComplete.set(true);
              // From here ConnectHandler owns the response and the callback and completes them
              // asynchronously (200 once the tunnel is up, or an error), so don't touch them.
              super.handleConnect(request, response, callback,
                                  request.getHttpURI().getHost() + ":" + request.getHttpURI().getPort());
              return true;
            }
            break;
          default:
        }

        sendEmptyResponse(response, callback, HttpStatus.FORBIDDEN_403);
        return true;
      }
    };
  }

  /**
   * Sends an empty response and completes the callback with the same single write,
   * so the connection stays usable for the next step of the NTLM handshake.
   */
  private static void sendEmptyResponse(org.eclipse.jetty.server.Response response, Callback callback, int status) {
    response.setStatus(status);
    response.getHeaders().put(HttpHeader.CONTENT_LENGTH, 0L);
    response.write(true, BufferUtil.EMPTY_BUFFER, callback);
  }

  @Test
  public void httpProxyToHttpsTargetTest() throws IOException, InterruptedException, ExecutionException,
    NoSuchAlgorithmException {
    try (AsyncHttpClient client = getAsyncHttpClient(new AsyncHttpClientConfig.Builder().setAcceptAnyCertificate(true).build())) {
      Request
        request = new RequestBuilder("GET").setProxyServer(ntlmProxy()).setUrl(getTargetUrl2()).build();
      Future<Response> responseFuture = client.executeRequest(request);
      Response response = responseFuture.get();
      Assert.assertNotNull(response);
      Assert.assertEquals(response.getStatusCode(), 200);
      Assert.assertEquals("127.0.0.1:" + port2, response.getHeader("x-host"));
    }
  }

  private ProxyServer ntlmProxy() throws UnknownHostException {
    ProxyServer proxyServer = new ProxyServer("127.0.0.1", port1, "Zaphod", "Beeblebrox").setNtlmDomain("Ursa-Minor");
    proxyServer.setNtlmHost("LightCity");
    proxyServer.setScheme(Realm.AuthScheme.NTLM);
    return proxyServer;
  }

}
