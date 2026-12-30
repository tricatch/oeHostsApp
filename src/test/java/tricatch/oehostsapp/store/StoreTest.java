package tricatch.oehostsapp.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StoreTest {

    @TempDir
    Path dir;

    private Store open() throws Exception {
        return Store.open(dir.resolve("oehostsapp.json"));
    }

    @Test
    void idsAreBase32() {
        String idPattern = "[0-9a-hjkmnp-tv-z]{14}";
        assertTrue(Store.newId().matches(idPattern));
        assertNotEquals(Store.newId(), Store.newId());
    }

    @Test
    void deselectAllTurnsEverySelectedItemOfOneKindOff() throws Exception {
        Store s = open();
        Store.Item a = s.createFrom(Store.Kind.HOSTS, "a", "1.1.1.1 a.test");
        Store.Item b = s.createFrom(Store.Kind.HOSTS, "b", "2.2.2.2 b.test");
        Store.Item c = s.createFrom(Store.Kind.HOSTS, "c", "3.3.3.3 c.test");
        Store.Item v = s.create(Store.Kind.VHOSTS, "en");
        s.toggleSelected(Store.Kind.HOSTS, a.id);
        s.toggleSelected(Store.Kind.HOSTS, c.id);
        s.toggleSelected(Store.Kind.VHOSTS, v.id);
        String untouched = b.updatedAt;
        long rev = s.revision();

        assertEquals(2, s.deselectAll(Store.Kind.HOSTS));
        assertEquals(rev + 1, s.revision(), "saved once");
        assertFalse(s.hasSelected(Store.Kind.HOSTS));
        assertEquals(untouched, b.updatedAt, "an item that was off is not touched");
        assertTrue(s.hasSelected(Store.Kind.VHOSTS), "the other kind keeps its selection");
        assertFalse(open().hasSelected(Store.Kind.HOSTS));

        // Nothing selected: nothing to save.
        assertEquals(0, s.deselectAll(Store.Kind.HOSTS));
        assertEquals(rev + 1, s.revision());
        assertEquals(1, s.deselectAll(Store.Kind.VHOSTS));
        assertFalse(s.hasSelected(Store.Kind.VHOSTS));
    }

    @Test
    void addItemsMatchesFoldersByNameAndKeepsNamesUnique() throws Exception {
        Store s = open();
        Store.Item mine = s.createFrom(Store.Kind.HOSTS, "Dev", "1.1.1.1 a.test");
        s.toggleSelected(Store.Kind.HOSTS, mine.id);
        Store.Folder team = s.createFolder(Store.Kind.HOSTS);
        s.updateFolder(Store.Kind.HOSTS, team.id, "Team", null);

        List<Store.Item> returned = s.addItems(Store.Kind.HOSTS, List.of(
                new Store.NewItem(null, "Dev", "2.2.2.2 b.test"),
                new Store.NewFolder("team"),
                new Store.NewItem("TEAM", " Shared ", "3.3.3.3 c.test"),
                new Store.NewFolder("Empty"),
                new Store.NewItem("Other", "", "")));

        assertEquals(List.of("Team", "Empty", "Other"), s.data.hostsFolders.stream().map(f -> f.name).toList());
        List<Store.Item> added = s.data.hosts.subList(1, 4);
        assertEquals(added, returned);
        assertEquals(List.of("Dev (2)", "Shared", "new hosts"), added.stream().map(i -> i.name).toList());
        assertNull(added.get(0).folderId);
        assertEquals(team.id, added.get(1).folderId);
        assertEquals(s.data.hostsFolders.get(2).id, added.get(2).folderId);
        assertTrue(added.stream().noneMatch(i -> i.selected), "nothing imported is selected");
        assertEquals(List.of("1.1.1.1 a.test"), s.selectedContents(Store.Kind.HOSTS));
        // The list shows the entries in their order, after what was there.
        assertEquals(List.of("Dev", "Team", "Dev (2)", "Empty", "Other"), s.tree(Store.Kind.HOSTS).stream()
                .map(n -> n.folder() != null ? n.folder().name : n.item().name).toList());
        // Saved: a new store reads the same.
        assertEquals(4, open().data.hosts.size());
    }

    @Test
    void createRenameUniqueNamesAndPersist() throws Exception {
        Store s = open();
        Store.Item a = s.create(Store.Kind.HOSTS, "en");
        Store.Item b = s.create(Store.Kind.HOSTS, "ko");
        assertEquals("new hosts", a.name);
        assertEquals("new hosts (2)", b.name);
        assertFalse(a.content.isEmpty());
        Store.StoreException e = assertThrows(Store.StoreException.class, () -> s.rename(Store.Kind.HOSTS, b.id, "NEW HOSTS"));
        assertEquals("name_taken", e.code);
        assertEquals("dev", s.rename(Store.Kind.HOSTS, b.id, " dev ").name);
        long rev = s.revision();
        assertTrue(s.toggleSelected(Store.Kind.HOSTS, b.id).selected);
        assertEquals(rev + 1, s.revision());
        assertTrue(Files.exists(dir.resolve("oehostsapp.json.bak")));

        Store again = open();
        assertEquals(2, again.data.hosts.size());
        assertEquals(List.of(b.content), again.selectedContents(Store.Kind.HOSTS));
        assertTrue(again.hasSelected(Store.Kind.HOSTS));
        assertFalse(again.hasSelected(Store.Kind.VHOSTS));
    }

    @Test
    void treeOrderAndFolderDelete() throws Exception {
        Store s = open();
        Store.Item a = s.create(Store.Kind.VHOSTS, "en");
        Store.Item b = s.create(Store.Kind.VHOSTS, "en");
        Store.Folder f = s.createFolder(Store.Kind.VHOSTS);
        s.updateFolder(Store.Kind.VHOSTS, f.id, null, true);
        s.saveTreeOrder(Store.Kind.VHOSTS, List.of(new Store.Placement(f.id, true, null),
                new Store.Placement(b.id, false, f.id), new Store.Placement(a.id, false, null)), f.id);
        assertEquals(List.of(b.id, a.id), s.list(Store.Kind.VHOSTS).stream().map(i -> i.id).toList());
        assertFalse(s.data.vhostFolders.get(0).collapsed, "dropping into a closed folder opens it");
        List<Store.Node> tree = s.tree(Store.Kind.VHOSTS);
        assertEquals(2, tree.size());
        assertEquals(f.id, tree.get(0).folder().id);
        assertEquals(List.of(b.id), tree.get(0).children().stream().map(i -> i.id).toList());
        assertEquals(a.id, tree.get(1).item().id);
        assertThrows(Store.StoreException.class,
                () -> s.saveTreeOrder(Store.Kind.VHOSTS, List.of(new Store.Placement("nope", false, null)), null));
        assertEquals("name_taken", assertThrows(Store.StoreException.class, () -> {
            Store.Folder g = s.createFolder(Store.Kind.VHOSTS);
            s.updateFolder(Store.Kind.VHOSTS, g.id, "NEW FOLDER", null);
        }).code);
        s.deleteFolder(Store.Kind.VHOSTS, f.id);
        assertTrue(s.data.vhosts.stream().allMatch(i -> i.folderId == null));
    }

    @Test
    void namesAreUniquePerFolder() throws Exception {
        Store s = open();
        Store.Item a = s.createFrom(Store.Kind.HOSTS, "dev", "");
        Store.Folder f = s.createFolder(Store.Kind.HOSTS);
        Store.Item b = s.createFrom(Store.Kind.HOSTS, "other", "");
        s.moveItem(Store.Kind.HOSTS, b.id, f.id);
        assertEquals("DEV", s.rename(Store.Kind.HOSTS, b.id, "DEV").name, "another folder may use the name");
        assertEquals("dev (2)", s.createFrom(Store.Kind.HOSTS, "dev", "").name, "the root already has it");

        // Moving into a folder that has the name is refused, by menu and by drag.
        assertEquals("name_taken", assertThrows(Store.StoreException.class,
                () -> s.moveItem(Store.Kind.HOSTS, a.id, f.id)).code);
        assertEquals("name_taken", assertThrows(Store.StoreException.class,
                () -> s.saveTreeOrder(Store.Kind.HOSTS, List.of(new Store.Placement(f.id, true, null),
                        new Store.Placement(b.id, false, f.id), new Store.Placement(a.id, false, f.id)), null)).code);
        assertNull(s.find(Store.Kind.HOSTS, a.id).folderId);
        s.moveItem(Store.Kind.HOSTS, b.id, f.id); // within its own folder: fine
        assertEquals("name_taken", assertThrows(Store.StoreException.class,
                () -> s.rename(Store.Kind.HOSTS, a.id, "dev (2)")).code);

        // Deleting the folder brings its items to the root, renaming a clash.
        s.deleteFolder(Store.Kind.HOSTS, f.id);
        assertEquals("DEV (3)", s.find(Store.Kind.HOSTS, b.id).name);
        assertNull(s.find(Store.Kind.HOSTS, b.id).folderId);
    }

    @Test
    void fillsWhatAnOlderFileLeavesOut() throws Exception {
        Files.writeString(dir.resolve("oehostsapp.json"), "{\"version\":1,\"settings\":{\"lang\":\"ko\",\"fwdproxy\":null}}");
        Store s = open();
        assertEquals("ko", s.data.settings.lang);
        assertEquals(Settings.DEFAULT_FWDPROXY_PORT, s.data.settings.fwdproxy.port);
        assertEquals("0.0.0.0", s.data.settings.reverseProxy.bind);
        assertTrue(s.data.launcher.openUrlEnabled);
        assertEquals(LauncherOptions.DEFAULT_EXTRA_ARGS, s.data.launcher.extraArgs);
    }

    @Test
    void opensAFileOfTheOlderFlatFormat() throws Exception {
        // Old keys are ignored, never a reason to refuse the file: profiles stay, those settings start over.
        Files.writeString(dir.resolve("oehostsapp.json"), "{\"version\":1,"
                + "\"hosts\":[{\"id\":\"aaaaaaaaaaaaa0\",\"name\":\"dev\",\"content\":\"1.1.1.1 a.test\",\"selected\":true}],"
                + "\"hostsConf\":{\"incognito\":\"true\"},\"proxyConf\":{\"vhost\":\"x\"},"
                + "\"settings\":{\"lang\":\"ko\",\"fwdproxyPort\":1234,\"fwdproxyLan\":true,\"windowX\":5,"
                + "\"uaPresets\":[{\"name\":\"m\",\"value\":\"Mobile\"}],\"urlPresets\":[]}}");
        Store s = open();
        assertEquals(List.of("1.1.1.1 a.test"), s.selectedContents(Store.Kind.HOSTS));
        assertEquals("ko", s.data.settings.lang);
        assertEquals(Settings.DEFAULT_FWDPROXY_PORT, s.data.settings.fwdproxy.port);
        assertTrue(s.data.settings.userAgentPresets.items.isEmpty());
    }

    @Test
    void refusesToOverwriteAnUnreadableDataFile() throws Exception {
        Files.writeString(dir.resolve("oehostsapp.json"), "{broken");
        assertThrows(Exception.class, this::open);
        assertEquals("{broken", Files.readString(dir.resolve("oehostsapp.json")));
    }

    @Test
    void backupRestoresOnlyChosenParts() throws Exception {
        Store s = open();
        s.create(Store.Kind.HOSTS, "en");
        s.create(Store.Kind.VHOSTS, "en");
        s.data.settings.fwdproxy.port = 4321;
        s.data.launcher.incognito = true;
        Path ca = Files.createDirectories(dir.resolve("ca"));
        Files.writeString(ca.resolve("ca.cer"), "CERT");
        Files.writeString(ca.resolve("ca.pfx"), "KEY");

        // Everything, CA included.
        Path all = dir.resolve("all.zip");
        Backup.write(Store.MAPPER.writeValueAsBytes(s.exportParts(true, true, true)), ca, all);
        Backup.Contents b = Backup.read(all);
        assertTrue(b.hasHosts() && b.hasVhosts() && b.hasSettings() && b.hasCa());
        assertEquals("CERT", new String(b.cert()));
        assertEquals("KEY", new String(b.key()));
        Store other = Store.open(dir.resolve("other.json"));
        other.create(Store.Kind.HOSTS, "en");
        other.create(Store.Kind.HOSTS, "en");
        other.restoreParts(b.data(), false, true, true);
        assertEquals(2, other.data.hosts.size(), "hosts not chosen: kept");
        assertFalse(other.data.launcher.incognito, "launcher options go with oeHosts");
        assertEquals(1, other.data.vhosts.size());
        assertEquals(4321, other.data.settings.fwdproxy.port);

        // oeHosts only, no CA.
        Path hostsOnly = dir.resolve("hosts.zip");
        Backup.write(Store.MAPPER.writeValueAsBytes(s.exportParts(true, false, false)), null, hostsOnly);
        b = Backup.read(hostsOnly);
        assertTrue(b.hasHosts());
        assertFalse(b.hasVhosts() || b.hasSettings() || b.hasCa());
        other.restoreParts(b.data(), true, false, false);
        assertEquals(1, other.data.hosts.size());
        assertTrue(other.data.launcher.incognito);
        assertEquals(1, other.data.vhosts.size());

        // Add mode keeps what is there: names get a suffix, folders match by name, presets are appended once.
        Store keep = Store.open(dir.resolve("keep.json"));
        Store.Item mine = keep.create(Store.Kind.HOSTS, "en");
        keep.data.settings.userAgentPresets.items.add(new Settings.Preset("a", "1"));
        keep.data.settings.userAgentPresets.text = "# mine\na | 1";
        keep.data.settings.fwdproxy.port = 1111;
        s.data.settings.userAgentPresets.items.add(new Settings.Preset("a", "1"));
        s.data.settings.userAgentPresets.items.add(new Settings.Preset("b", "2"));
        Store.Folder f = s.createFolder(Store.Kind.VHOSTS);
        s.moveItem(Store.Kind.VHOSTS, s.data.vhosts.get(0).id, f.id);
        keep.mergeParts(s.exportParts(true, true, true), true, true, true);
        keep.mergeParts(s.exportParts(true, true, true), false, false, true);
        assertEquals(2, keep.data.hosts.size());
        assertEquals(mine.name, keep.data.hosts.get(0).name);
        assertEquals(mine.name + " (2)", keep.data.hosts.get(1).name);
        assertEquals(1, keep.data.vhostFolders.size());
        assertEquals(keep.data.vhostFolders.get(0).id, keep.data.vhosts.get(0).folderId);
        assertEquals(2, keep.data.settings.userAgentPresets.items.size());
        assertEquals("# mine\na | 1\nb | 2\n", keep.data.settings.userAgentPresets.text);
        assertEquals(1111, keep.data.settings.fwdproxy.port);
        assertFalse(keep.data.launcher.incognito, "add mode keeps the launcher options");

        // The SSL proxy: overwriting brings the domains but never flips this PC's switch; adding changes neither.
        s.data.settings.sslProxy.enabled = true;
        s.data.settings.sslProxy.domains = "api.example.test";
        Store target = Store.open(dir.resolve("ssl.json"));
        target.restoreParts(s.exportParts(false, false, true), false, false, true);
        assertFalse(target.data.settings.sslProxy.enabled, "a backup cannot switch decryption on");
        assertEquals("api.example.test", target.data.settings.sslProxy.domains);
        target.data.settings.sslProxy.enabled = true;
        s.data.settings.sslProxy.enabled = false;
        s.data.settings.sslProxy.domains = "*";
        target.mergeParts(s.exportParts(false, false, true), false, false, true);
        assertTrue(target.data.settings.sslProxy.enabled);
        assertEquals("api.example.test", target.data.settings.sslProxy.domains);

        // Blocked domains: the list comes along, the switch does not.
        s.data.settings.blocking.enabled = true;
        s.data.settings.blocking.hosts = "ads.test";
        target.restoreParts(s.exportParts(false, false, true), false, false, true);
        assertFalse(target.data.settings.blocking.enabled);
        assertEquals("ads.test", target.data.settings.blocking.hosts);

        // The external proxy stays this PC's own, address and all.
        s.data.settings.externalProxy.enabled = true;
        s.data.settings.externalProxy.server = "elsewhere.test:8080";
        target.data.settings.externalProxy.server = "mine.test:3128";
        target.restoreParts(s.exportParts(false, false, true), false, false, true);
        assertFalse(target.data.settings.externalProxy.enabled);
        assertEquals("mine.test:3128", target.data.settings.externalProxy.server);

        // The MCP server: a backup carries its port but neither its switch nor its token.
        s.data.settings.mcp.enabled = true;
        s.data.settings.mcp.port = 40123;
        s.data.settings.mcp.traffic = true;
        String token = s.mcpToken();
        com.fasterxml.jackson.databind.JsonNode backup = s.exportParts(true, true, true);
        assertFalse(backup.toString().contains(token), "the MCP token stays out of backups");
        Store mcp = Store.open(dir.resolve("mcp.json"));
        mcp.data.settings.mcp.enabled = false;
        mcp.data.settings.mcp.traffic = false;
        mcp.restoreParts(backup, true, true, true);
        assertFalse(mcp.data.settings.mcp.enabled, "a backup cannot switch the MCP server on");
        assertFalse(mcp.data.settings.mcp.traffic, "nor turn on offering the traffic");
        assertEquals(40123, mcp.data.settings.mcp.port);
        assertNull(mcp.data.mcpToken);
        assertNotEquals(token, mcp.mcpToken());

        // The last-run version stays on this PC: a restored backup never claims an update.
        s.swapLastRunVersion("0.1.0");
        assertFalse(s.exportParts(true, true, true).has("lastRunVersion"));
        mcp.restoreParts(s.exportParts(true, true, true), true, true, true);
        assertNull(mcp.data.lastRunVersion);

        Files.writeString(dir.resolve("not.zip"), "plain text");
        assertThrows(java.io.IOException.class, () -> Backup.read(dir.resolve("not.zip")));
    }

    @Test
    void remembersTheLastRunVersion() throws Exception {
        Store s = Store.open(dir.resolve("versions.json"));
        assertNull(s.swapLastRunVersion("0.4.1"));
        assertEquals("0.4.1", s.swapLastRunVersion("0.4.2"));
        // Saved: a new start reads it back.
        assertEquals("0.4.2", Store.open(dir.resolve("versions.json")).swapLastRunVersion("0.4.2"));
    }

    @Test
    void importsLeaveOutInvalidItemsAndKeepThisPcsDevices() throws Exception {
        Store s = open();
        s.data.settings.fwdproxy.devices.add(new Settings.Device("10.0.0.1", false, null, null));
        com.fasterxml.jackson.databind.JsonNode backup = Store.MAPPER.readTree("""
                {"hosts":[{"name":"good","content":"1.1.1.1 a.test"},{"id":"x","name":"bad","content":"oops"},null],
                 "hostsFolders":[],
                 "vhosts":[{"id":"v","name":"broken","content":"nothing: here","selected":true}],"vhostFolders":[],
                 "settings":{"fwdproxy":{"devices":[{"ip":"10.0.0.1","allowed":true}]}}}""");

        assertEquals(List.of("bad", "broken"), s.mergeParts(backup, true, true, true));
        assertEquals(List.of("good"), s.list(Store.Kind.HOSTS).stream().map(i -> i.name).toList());
        assertTrue(s.data.vhosts.isEmpty());

        assertEquals(List.of("bad", "broken"), s.restoreParts(backup, true, true, true));
        assertEquals(1, s.data.hosts.size());
        assertNotNull(s.data.hosts.get(0).id, "an item without an id gets one");
        assertTrue(s.data.vhosts.isEmpty());
        assertEquals(1, s.data.settings.fwdproxy.devices.size());
        assertFalse(s.data.settings.fwdproxy.devices.get(0).allowed, "a backup lets no device in");
    }
}
