// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import org.eclipse.jgit.errors.TransportException;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.BasePackFetchConnection;
import org.eclipse.jgit.transport.BasePackPushConnection;
import org.eclipse.jgit.transport.FetchConnection;
import org.eclipse.jgit.transport.PackTransport;
import org.eclipse.jgit.transport.PreReceiveHook;
import org.eclipse.jgit.transport.PushConnection;
import org.eclipse.jgit.transport.ReceivePack;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.TransportProtocol;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UploadPack;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A bare repository served the way the case library serves a project memory repository: every push goes through
 * {@link MemoryReceiveGuard} before refs move. Reached with the URL that {@link #url} returns, through the same
 * fetch and push calls the sync uses.
 */
final class GuardedHub {

    private static final String SCHEME = "awdguard";
    private static final Map<String, Served> SERVED = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT = new AtomicInteger();

    private record Served(Path dir, MemoryRealm realm, PreReceiveHook hook) { }

    /** JGit only keeps a weak reference to a registered protocol. */
    private static final TransportProtocol PROTOCOL = new TransportProtocol() {
        @Override
        public String getName() {
            return "guarded memory hub";
        }

        @Override
        public Set<String> getSchemes() {
            return Set.of(SCHEME);
        }

        @Override
        public boolean canHandle(URIish uri, Repository local, String remoteName) {
            return SCHEME.equals(uri.getScheme());
        }

        @Override
        public Transport open(URIish uri, Repository local, String remoteName) throws TransportException {
            Served served = SERVED.get(uri.getHost());
            if (served == null) throw new TransportException(uri, "unknown hub");
            return new Guarded(local, uri, served);
        }
    };

    static {
        Transport.register(PROTOCOL);
    }

    private GuardedHub() {
    }

    /** The bare repository at {@code dir}, served for {@code realm}. */
    static String url(Path dir, MemoryRealm realm) {
        return url(dir, realm, MemoryReceiveGuard.preReceive(realm));
    }

    /** The bare repository at {@code dir}, with {@code hook} deciding what it takes. */
    static String url(Path dir, MemoryRealm realm, PreReceiveHook hook) {
        String host = "hub" + NEXT.incrementAndGet();
        SERVED.put(host, new Served(dir, realm, hook));
        return SCHEME + "://" + host + "/memory.git";
    }

    private static final class Guarded extends Transport implements PackTransport {
        private final Served served;

        Guarded(Repository local, URIish uri, Served served) {
            super(local, uri);
            this.served = served;
        }

        private Repository remote() throws TransportException {
            try {
                return new FileRepositoryBuilder().setGitDir(served.dir().toFile()).setMustExist(true).build();
            } catch (IOException e) {
                throw new TransportException(uri, "cannot open hub", e);
            }
        }

        @Override
        public FetchConnection openFetch() throws TransportException {
            Repository remote = remote();
            return new Fetch(this, remote);
        }

        @Override
        public PushConnection openPush() throws TransportException {
            Repository remote = remote();
            return new Push(this, remote, served.hook());
        }

        @Override
        public void close() {
        }
    }

    /** Two pipes and a thread that runs the server side; the same shape as JGit's in-process connections. */
    private static final class Pipes {
        final PipedInputStream clientIn = new PipedInputStream(64 * 1024);
        final PipedInputStream serverIn = new PipedInputStream(64 * 1024);
        final PipedOutputStream clientOut;
        final PipedOutputStream serverOut;

        Pipes() throws IOException {
            clientOut = new PipedOutputStream(serverIn);
            serverOut = new PipedOutputStream(clientIn);
        }

        interface Side {
            void run(InputStream in, OutputStream out) throws IOException;
        }

        Thread serve(String name, Repository remote, Side side) {
            Thread t = new Thread(() -> {
                try {
                    side.run(serverIn, serverOut);
                } catch (IOException ignored) {
                    // the client sees a broken pipe
                } finally {
                    try {
                        serverIn.close();
                        serverOut.close();
                    } catch (IOException ignored) {
                    }
                    remote.close();
                }
            }, name);
            t.setDaemon(true);
            t.start();
            return t;
        }
    }

    private static final class Fetch extends BasePackFetchConnection {
        private final Thread worker;

        Fetch(PackTransport transport, Repository remote) throws TransportException {
            super(transport);
            Pipes pipes;
            try {
                pipes = new Pipes();
            } catch (IOException e) {
                remote.close();
                throw new TransportException(uri, "pipe", e);
            }
            worker = pipes.serve("guarded-hub-upload", remote, (in, out) -> new UploadPack(remote).upload(in, out, null));
            init(pipes.clientIn, pipes.clientOut);
            readAdvertisedRefs();
        }

        @Override
        public void close() {
            super.close();
            join(worker);
        }
    }

    private static final class Push extends BasePackPushConnection {
        private final Thread worker;

        Push(PackTransport transport, Repository remote, PreReceiveHook hook) throws TransportException {
            super(transport);
            Pipes pipes;
            try {
                pipes = new Pipes();
            } catch (IOException e) {
                remote.close();
                throw new TransportException(uri, "pipe", e);
            }
            worker = pipes.serve("guarded-hub-receive", remote, (in, out) -> {
                ReceivePack rp = new ReceivePack(remote);
                rp.setPreReceiveHook(hook);
                rp.receive(in, out, null);
            });
            init(pipes.clientIn, pipes.clientOut);
            readAdvertisedRefs();
        }

        @Override
        public void close() {
            super.close();
            join(worker);
        }
    }

    private static void join(Thread t) {
        try {
            t.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
