// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.RemoteException;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/** Menghubungkan ke ShellService lewat Shizuku (UserService, cara yang didukung di API 13). */
final class ShizukuShell implements Shell {
    private final Shizuku.UserServiceArgs args;
    private volatile IShell service;
    private volatile CountDownLatch ready = new CountDownLatch(1);

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IShell.Stub.asInterface(binder);
            ready.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            ready = new CountDownLatch(1);
        }
    };

    ShizukuShell(Context c) {
        args = new Shizuku.UserServiceArgs(new ComponentName(c.getPackageName(), ShellService.class.getName()))
                .daemon(false).processNameSuffix("shell").debuggable(false).version(1);
    }

    void bind() {
        Shizuku.bindUserService(args, connection);
    }

    void unbind() {
        Shizuku.unbindUserService(args, connection, true);
    }

    @Override
    public Result run(String... argv) throws IOException {
        if (!Allowlist.allowed(argv)) throw new IOException("perintah tidak diizinkan");
        try {
            if (!ready.await(10, TimeUnit.SECONDS) || service == null) throw new IOException("layanan Shizuku belum siap");
            String[] r = service.run(argv, 15000);
            return new Result(Integer.parseInt(r[0]), r[1], r[2]);
        } catch (RemoteException | NumberFormatException e) {
            throw new IOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
