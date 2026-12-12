/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package org.drftpd.master.commands.serverstatus;

import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.util.Bytes;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.Master;
import org.drftpd.master.commands.*;
import org.drftpd.master.event.WorkerPoolStatus;
import org.drftpd.master.network.Session;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.util.Time;
import org.drftpd.master.vfs.CommitManager;
import org.drftpd.slave.exceptions.ObjectNotFoundException;

import java.io.IOException;
import java.lang.management.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * @author fr0w
 * @version $Id$
 */
public class ServerStatus extends CommandInterface {
    protected static final Key<Long> CONNECTTIME = new Key<>(ServerStatus.class, "connecttime");
    private static final Path PROC_LOAD_AVERAGE = Path.of("/proc/loadavg");

    private ResourceBundle _bundle;

    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);
        StatusSubscriber.checkSubscription();
        _bundle = cManager.getResourceBundle();
    }

    public CommandResponse doMasterUptime(CommandRequest request) {
        CommandResponse response = new CommandResponse(200);
        Map<String, Object> env = new HashMap<>();

        long uptime = ManagementFactory.getRuntimeMXBean().getUptime();
        env.put("uptime", Time.formatTime(uptime));
        response.setMessage(request.getSession().jprintf(_bundle, "status.master.uptime", env, request.getUser()));

        return response;
    }

    public CommandResponse doSlaveUptime(CommandRequest request) throws ImproperUsageException {
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        Map<String, Object> env = new HashMap<>();

        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }

        String slaveName = request.getArgument();
        Session session = request.getSession();

        try {
            RemoteSlave rslave = GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave(slaveName);
            response.addComment(makeOutput(session, rslave));
        } catch (ObjectNotFoundException e2) {
            env.put("slave", slaveName);
            response.addComment(session.jprintf(_bundle, env, "status.slave.notfound"));
        }
        return response;
    }

    public CommandResponse doSlavesUptime(CommandRequest request) {
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        List<RemoteSlave> rslaves = GlobalContext.getGlobalContext().getSlaveManager().getSlaves();

        for (RemoteSlave rslave : rslaves) {
            response.addComment(makeOutput(request.getSession(), rslave));
        }

        return response;
    }

    private String makeOutput(Session session, RemoteSlave rslave) {
        Map<String, Object> env = new HashMap<>();

        env.put("slave", rslave.getName());

        if (rslave.isAvailable()) {
            long connectTime = rslave.getTransientKeyedMap().getObjectLong(CONNECTTIME);
            long uptime = System.currentTimeMillis() - connectTime;
            env.put("uptime", Time.formatTime(uptime));
            return session.jprintf(_bundle, env, "status.slave.uptime");
        }
        return session.jprintf(_bundle, env, "status.slave.offline");
    }

    public CommandResponse doStatus(CommandRequest request) throws ImproperUsageException {
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        Map<String, Object> env = new HashMap<>();
        Session session = request.getSession();

        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }

        String args = request.getArgument().toLowerCase().replaceAll(",", " ");
        StringTokenizer st = new StringTokenizer(args);
        boolean isAll = args.contains("all");

        // avoid output repetition
        // ex: gc, vm, all

        while (st.hasMoreTokens()) {
            String arg = st.nextToken().trim();
            if (arg.equals("all")) {
                // avoid output repetition
                isAll = true;
            }

            if (arg.equals("os") || isAll) {
                OperatingSystemMXBean omx = ManagementFactory.getOperatingSystemMXBean();
                LoadAverages loadAverages = readLoadAverages(omx);
                env.put("os.name", omx.getName());
                env.put("os.version", omx.getVersion());
                env.put("os.arch", omx.getArch());
                response.addComment(session.jprintf(_bundle, env, "status.osinfo"));

                env.put("load.one", formatLoadAverage(loadAverages.oneMinute()));
                env.put("load.five", formatLoadAverage(loadAverages.fiveMinutes()));
                env.put("load.fifteen", formatLoadAverage(loadAverages.fifteenMinutes()));
                response.addComment(session.jprintf(_bundle, env, "status.loadaverage"));
            }

            if (arg.equals("vm") || isAll) {
                RuntimeMXBean rmx = ManagementFactory.getRuntimeMXBean();
                env.put("vm.name", rmx.getVmName());
                env.put("vm.version", System.getProperty("java.version"));
                env.put("vm.vendor", rmx.getVmVendor());
                response.addComment(session.jprintf(_bundle, env, "status.vminfo"));
            }

            if (arg.equals("memory") || isAll) {
                MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                env.put("heap.used", Bytes.formatBytes(heap.getUsed()));
                env.put("heap.available", Bytes.formatBytes(heap.getCommitted()));
                env.put("heap.max", Bytes.formatBytes(heap.getMax()));
                response.addComment(session.jprintf(_bundle, env, "status.heap"));

                MemoryUsage nonheap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
                env.put("nonheap.used", Bytes.formatBytes(nonheap.getUsed()));
                env.put("nonheap.available", Bytes.formatBytes(nonheap.getCommitted()));
                env.put("nonheap.max", Bytes.formatBytes(nonheap.getMax()));
                response.addComment(session.jprintf(_bundle, env, "status.nonheap"));
            }

            if (arg.equals("classes") || isAll) {
                ClassLoadingMXBean cmx = ManagementFactory.getClassLoadingMXBean();
                env.put("loaded.classes", cmx.getLoadedClassCount());
                env.put("unloaded.classes", cmx.getUnloadedClassCount());
                env.put("total.classes", cmx.getTotalLoadedClassCount());
                response.addComment(session.jprintf(_bundle, env, "status.classes"));
            }

            if (arg.equals("threads") || isAll) {
                ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
                env.put("current.threads", tmx.getThreadCount());
                env.put("max.threads", tmx.getPeakThreadCount());
                env.put("total.threads", tmx.getTotalStartedThreadCount());
                response.addComment(session.jprintf(_bundle, env, "status.threads"));

                env.put("available.processors", Runtime.getRuntime().availableProcessors());
                response.addComment(session.jprintf(_bundle, env, "status.processors"));
            }

            if (arg.equals("gc") || isAll) {
                long collectionCount = 0;
                long collectionTime = 0;
                for (GarbageCollectorMXBean gmx : ManagementFactory.getGarbageCollectorMXBeans()) {
                    collectionCount += gmx.getCollectionCount();
                    collectionTime += gmx.getCollectionTime();
                }
                env.put("collection.count", String.valueOf(collectionCount));

                if (collectionTime > 1000)
                    env.put("collection.time", Time.formatTime(collectionTime));
                else
                    env.put("collection.time", collectionTime + "ms");

                response.addComment(session.jprintf(_bundle, env, "status.gcinfo"));
            }

            if (arg.equals("cm") || isAll) {
                CommitManager cm = CommitManager.getCommitManager();
                env.put("cm.queue", cm.getQueueSize());
                env.put("cm.state", cm.getThreadState());

                response.addComment(session.jprintf(_bundle, env, "status.cminfo"));
            }

            if (isAll) {
                for (WorkerPoolStatus status : GlobalContext.getWorkerPoolStatuses()) {
                    env.put("worker.name", status.name());
                    env.put("worker.core", status.coreThreads());
                    env.put("worker.max", status.maxThreads());
                    env.put("worker.current", status.currentThreads());
                    env.put("worker.active", status.activeThreads());
                    env.put("worker.queued", status.queuedTasks());
                    response.addComment(session.jprintf(_bundle, env, "status.worker"));
                }

                env.put("fifo.size", GlobalContext.getEventService().getQueueSize());
                response.addComment(session.jprintf(_bundle, env, "status.fifo"));

                env.put("fifo.details", GlobalContext.getEventService().getQueueSummary());
                response.addComment(session.jprintf(_bundle, env, "status.fifodetails"));

                env.put("fifo2.size", GlobalContext.getEventServiceSiteBotPriority().getQueueSize());
                response.addComment(session.jprintf(_bundle, env, "status.fifo2"));

                env.put("fifo2.details", GlobalContext.getEventServiceSiteBotPriority().getQueueSummary());
                response.addComment(session.jprintf(_bundle, env, "status.fifo2details"));

                env.put("fifo3.size", GlobalContext.getEventServiceSlowest().getQueueSize());
                response.addComment(session.jprintf(_bundle, env, "status.fifo3"));

                env.put("fifo3.details", GlobalContext.getEventServiceSlowest().getQueueSummary());
                response.addComment(session.jprintf(_bundle, env, "status.fifo3details"));
            }

            if (isAll) {
                // no need to output repeated
                break;
            }
        }

        return response;
    }

    static String formatLoadAverage(double loadAverage) {
        return loadAverage < 0.0D ? "unavailable" : String.format(Locale.ROOT, "%.2f", loadAverage);
    }

    private static LoadAverages readLoadAverages(OperatingSystemMXBean operatingSystem) {
        try {
            return parseLoadAverages(Files.readString(PROC_LOAD_AVERAGE));
        } catch (IOException | IllegalArgumentException | SecurityException ignored) {
            return new LoadAverages(operatingSystem.getSystemLoadAverage(), -1.0D, -1.0D);
        }
    }

    static LoadAverages parseLoadAverages(String value) {
        String[] fields = value.trim().split("\\s+");
        if (fields.length < 3) {
            throw new IllegalArgumentException("Invalid /proc/loadavg value");
        }
        return new LoadAverages(Double.parseDouble(fields[0]), Double.parseDouble(fields[1]),
                Double.parseDouble(fields[2]));
    }

    record LoadAverages(double oneMinute, double fiveMinutes, double fifteenMinutes) {
    }
}
