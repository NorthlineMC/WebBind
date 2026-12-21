package com.ctmc.verify;

import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class CTMCVerify extends JavaPlugin implements Listener {

    private record Visit(long start, long nano, String name) {}
    private void begin(Player p) {
        joined.put(p.getUniqueId(),new Visit(System.currentTimeMillis()/1000,System.nanoTime(),p.getName()));
    }
    private final Map<UUID,Visit> joined = new HashMap<>();
    private final java.util.concurrent.ScheduledExecutorService sender =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private volatile String realm, reportUrl, reportKey;
    private Path pending;

    @EventHandler
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        begin(e.getPlayer());
    }

    private void startReports() {
        realm = getConfig().getString("server-id","main");
        reportKey = apiKey;
        reportUrl = getConfig().getString("session-url",apiUrl.replace("/api/game/confirm-verify","/api/realms/session"));
        if (!realm.matches("[a-z0-9_-]{1,32}") || reportKey.isBlank()) {
            getLogger().warning("请设置 server-id 和 api-key 后重启以启用时长上报");
            return;
        }
        if(reportUrl.endsWith("/session")) {
            rewardBase=reportUrl.substring(0,reportUrl.lastIndexOf('/')+1);
            Bukkit.getScheduler().runTaskTimer(this,()->pollRewards(null),100L,300L);
        }
        pending = getDataFolder().toPath().resolve("pending-" + realm);
        for (Player p : Bukkit.getOnlinePlayers()) begin(p);
        sender.scheduleWithFixedDelay(() -> {
            File[] files = pending.toFile().listFiles((d,n) -> n.endsWith(".json"));
            if (files != null) for (File f : files) {
                if (sender.isShutdown() || !sendReport(f.toPath())) break;
            }
        }, 1, 60, java.util.concurrent.TimeUnit.SECONDS);
    }

    private void pollRewards(UUID target) {
        if(rewardBase==null) return;
        List<String> ids = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) if(target==null || target.equals(p.getUniqueId())) ids.add(p.getUniqueId().toString());
        if (ids.isEmpty()) return;
        String json = "{\"server\":\"" + realm + "\",\"online\":[\"" + String.join("\",\"",ids) + "\"]}";
        sender.execute(() -> {
            try {
                String job = postForReward("poll",json);
                if (job == null) return;
                String id = extractJsonString(job,"id");
                String reward = extractJsonString(job,"reward");
                UUID uuid = UUID.fromString(extractJsonString(job,"uuid"));
                if (id == null || !id.matches("[0-9]+") || reward == null || !reward.matches("[a-z0-9_-]{1,48}")) return;
                Bukkit.getScheduler().runTask(this, () -> deliverReward(uuid,reward,id));
            } catch (Exception e) { getLogger().warning("拉取奖品失败: " + e.getMessage()); }
        });
    }

    private String postForReward(String endpoint,String json) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)new URL(rewardBase+endpoint).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type","application/json");
            conn.setRequestProperty("X-Server-ID", realm);
        conn.setRequestProperty("X-API-Key",reportKey);
            conn.setDoOutput(true);
            try(OutputStream out=conn.getOutputStream()){ out.write(json.getBytes(StandardCharsets.UTF_8)); }
            int status=conn.getResponseCode();
            if(status==204) return null;
            if(status!=200) throw new IOException("HTTP "+status);
            try(InputStream in=conn.getInputStream()){return new String(in.readNBytes(65536),StandardCharsets.UTF_8);}
        } finally {conn.disconnect();}
    }

    private volatile String rewardBase;
    private final Set<UUID> prizeRequests=java.util.concurrent.ConcurrentHashMap.newKeySet();
    private void requestPrize(Player player,boolean roll,String code){
        UUID uuid=player.getUniqueId();
        if(!prizeRequests.add(uuid)){
            player.sendMessage("§e正在处理上一次请求，请稍候");
            return;
        }
        String json="{\"server\":\""+realm+"\",\"uuid\":\""+uuid+"\",\"code\":\""+code+"\"}";
        String website=rewardBase.replace("/api/realms/","/profile");
        sender.execute(()->{
            try{
                String response=postForReward(roll?"roll":"redeem",json);
                String id=extractJsonString(response,"id");
                if(id==null||!id.matches("[0-9]+")) throw new IOException();
                if(roll){
                    String name=extractJsonString(response,"prize");
                    String mode=extractJsonString(response,"mode");
                    String message="none".equals(mode)?"§e本次未中奖":"§a恭喜获得 "+name+"！ "+website+(("command".equals(mode)||"game".equals(mode))?"?prize="+id:"")+"#rewards";
                    Bukkit.getScheduler().runTask(this,()->player.sendMessage(message));
                }else{
                    String reward=extractJsonString(response,"reward");
                    if(!uuid.toString().equals(extractJsonString(response,"uuid"))) throw new IOException();
                    String encoded=extractJsonString(response,"command64");
                    if(encoded!=null){
                        String command=new String(Base64.getDecoder().decode(encoded),StandardCharsets.UTF_8);
                        if(!validWebReward(command)) throw new IOException();
                        Bukkit.getScheduler().runTask(this,()->dispatchReward(uuid,"web",id,command));
                        return;
                    }
                    if(reward==null||!reward.matches("[a-z0-9_-]{1,48}")) throw new IOException();
                    Bukkit.getScheduler().runTask(this,()->deliverReward(uuid,reward,id));
                }
            }catch(Exception e){
                String msg="HTTP 409".equals(e.getMessage())?(roll?"活动未开启、时长不足或奖品不足":"兑换码无效，请检查服务器、绑定角色及有效期"):
                    "HTTP 403".equals(e.getMessage())?"请检查角色绑定、网站邮箱验证和插件配置":"请求结果未知，请先查看网站「我的奖品」";
                Bukkit.getScheduler().runTask(this,()->player.sendMessage("§c"+msg));
            }finally{prizeRequests.remove(uuid);}
        });
    }
    private void deliverReward(UUID uuid,String reward,String id) {
        dispatchReward(uuid,reward,id,getConfig().getString("rewards."+reward,""));
    }
    static boolean validWebReward(String command){
        if(command.codePointCount(0,command.length())>10000) return false;
        for(String line:command.split("\n",-1)){
            if(!line.contains("{player}") || !line.matches("[a-zA-Z0-9_.:-]+ +.+")
                || line.matches("(?i)(?:[^ ]+:)?wb +.*") || line.chars().anyMatch(Character::isISOControl)) return false;
        }
        return true;
    }

    private void dispatchReward(UUID uuid,String reward,String id,String command){
        Player p=Bukkit.getPlayer(uuid);
        boolean success=false;
        try {
            if(p!=null && p.isOnline() && !command.isBlank() && p.getName().matches("[a-zA-Z0-9_]{1,16}"))
                for(String line:command.split("\n")){
                    success=false;
                    success=Bukkit.dispatchCommand(Bukkit.getConsoleSender(),line.replace("{player}",p.getName()));
                    if(!success) break;
                }
        } catch(RuntimeException ex){getLogger().warning(ex.getMessage());}
        if(p!=null) p.sendMessage(success?"§a奖励指令已提交":"§c发奖失败，请联系管理员核实 #"+id);
        getLogger().info("奖励 #"+id+" "+reward+" "+uuid+" 指令提交="+success);
        String ack="{\"server\":\""+realm+"\",\"id\":\""+id+"\",\"ok\":"+success+"}";
        sender.execute(()->{
            try {
                if(postJson(rewardBase+"ack",ack,reportKey)!=200) throw new IOException("未确认");
            } catch(Exception ex){getLogger().warning("请人工核实奖品 #"+id);}
        });
    }

    private boolean sendReport(Path file) {
        try {
            int status = postJson(reportUrl, Files.readString(file), reportKey);
            if (status == 200) {
                Files.delete(file);
                return true;
            }
            getLogger().warning("时长上报失败 HTTP " + status);
        } catch (Exception ex) { getLogger().warning("时长待补报: " + ex.getMessage()); }
        return false;
    }

    private void finish(UUID uuid) {
        Visit start = joined.remove(uuid);
        if (start == null || pending == null) return;
        long seconds = (System.nanoTime() - start.nano()) / 1000000000L;
        if (seconds < 1) return;
        UUID event = UUID.randomUUID();
        String json = String.format(Locale.ROOT,"{\"server\":\"%s\",\"event\":\"%s\",\"uuid\":\"%s\",\"seconds\":%d,\"started\":%d,\"name\":\"%s\"}",
            realm,event,uuid,seconds,start.start(),escapeJson(start.name()));
        sender.execute(() -> {
            try {
                Files.createDirectories(pending);
                Path file = Files.writeString(pending.resolve(event + ".json"), json);
                if (!sender.isShutdown()) sendReport(file);
            } catch (IOException ex) { getLogger().severe("时长写入失败: " + ex.getMessage()); }
        });
    }

    private String apiUrl;
    private volatile String apiKey;
    private String syncUrl;
    private int syncInterval;
    private Path worldRoot;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        apiUrl = getConfig().getString("api-url", "http://localhost:3000/api/game/confirm-verify");
        apiKey = getConfig().getString("api-key", "");
        syncUrl = getConfig().getString("sync-url", "http://localhost:3000/api/inventory/sync");
        syncInterval = Math.max(10, getConfig().getInt("sync-interval", 60));

        getServer().getPluginManager().registerEvents(this, this);
        startReports();
        worldRoot=resolveRoot(Bukkit.getWorlds().get(0).getWorldFolder().toPath(),Bukkit.getWorldContainer().toPath());
        getLogger().info("背包存档目录 "+worldRoot);
        startInventorySync();

        getLogger().info("WebBind v1.12 已启用 - DAT 文件推送模式");
        getLogger().info("  背包同步: " + syncUrl + " (每 " + syncInterval + " 秒)");
    }

    @Override
    public void onDisable() {
        for (UUID id : new ArrayList<>(joined.keySet())) finish(id);
        sender.shutdown();
        try { sender.awaitTermination(12, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        getLogger().info("WebBind 已卸载");
    }

    // 玩家退出时推送 .dat（延迟 1 秒等 Minecraft 保存）
    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        finish(player.getUniqueId());
        Bukkit.getScheduler().runTaskLater(this, () -> syncPlayerDat(player), 20L);
    }

    // 定时同步所有在线玩家
    private void startInventorySync() {
        long ticks = syncInterval * 20L;
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (syncUrl == null || syncUrl.isEmpty()) return;

            List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
            Map<Player,String> fallback=new HashMap<>();
            for(Player p:players) if(!Files.isRegularFile(playerFile(worldRoot,p.getUniqueId()))) fallback.put(p,snapshot(p));
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                if (players.isEmpty()) return;

                StringBuilder sb = new StringBuilder();
                sb.append("{\"players\":[");
                int count = 0;

                for (Player p : players) {
                    String b64 = readDatFile(p);
                    if (b64 == null) {
                        if(fallback.containsKey(p)){
                            if(count++>0) sb.append(",");
                            sb.append(fallback.get(p));
                        }
                        continue;
                    }
                    if (count > 0) sb.append(",");
                    sb.append("{\"uuid\":\"")
                      .append(escapeJson(p.getUniqueId().toString()))
                      .append("\",\"name\":\"")
                      .append(escapeJson(p.getName()))
                      .append("\",\"datFile\":\"")
                      .append(b64)
                      .append("\"}");
                    count++;
                }
                sb.append("]}");

                if (count == 0) return;

                try {
                    int status = postJson(syncUrl, sb.toString());
                    if (status >= 200 && status < 300) {
                        getLogger().info("[背包同步] 已上报 " + count + " 个玩家 .dat");
                    } else {
                        getLogger().warning("[背包同步] 上报失败，HTTP " + status);
                    }
                } catch (Exception e) {
                    getLogger().warning("[背包同步] 网络错误: " + e.getMessage());
                }
            });
        }, 100L, ticks);
    }

    private void syncPlayerDat(Player player) {
        boolean feedback=player.isOnline();
        String fallback=snapshot(player);
        if(feedback){
            try{player.saveData();}
            catch(RuntimeException error){getLogger().warning("保存存档失败，将使用在线背包");}
        }
        if (syncUrl == null || syncUrl.isEmpty()) return;

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            String b64 = readDatFile(player);
            String json = b64==null?"{\"players\":["+fallback+"]}": "{\"players\":[{\"uuid\":\""
                + escapeJson(player.getUniqueId().toString())
                + "\",\"name\":\""
                + escapeJson(player.getName())
                + "\",\"datFile\":\""
                + b64 + "\"}]}";

            try {
                int status=postJson(syncUrl,json);
                reportSync(player,feedback,status==200?"§a背包已同步，请刷新网站":"§c同步失败，HTTP "+status);
            } catch (Exception e) {
                reportSync(player,feedback,"§c背包同步失败："+e.getMessage());
            }
        });
    }

    private void reportSync(Player p,boolean feedback,String message){
        if(message.startsWith("§c")) getLogger().warning(message);
        if(feedback) Bukkit.getScheduler().runTask(this,()->{
            if(p.isOnline()) p.sendMessage(message);
        });
    }

    static Path resolveRoot(Path folder,Path container){
        Path root=folder.toAbsolutePath().normalize();
        for(Path dir=root;dir!=null;dir=dir.getParent()){
            if(Files.isRegularFile(dir.resolve("level.dat")) &&
               (Files.isDirectory(dir.resolve("players/data"))||Files.isDirectory(dir.resolve("playerdata")))) return dir;
        }
        Properties props=new Properties();
        try(InputStream in=Files.newInputStream(Path.of("server.properties"))){
            props.load(in);
            Path configured=container.resolve(props.getProperty("level-name","world")).toAbsolutePath().normalize();
            if(Files.isDirectory(configured)) return configured;
        }catch(IOException ignored){}
        return root;
    }

    private String snapshot(Player player){
        StringJoiner items=new StringJoiner(",","[","]");
        ItemStack[] contents=player.getInventory().getContents();
        for(int i=0;i<contents.length;i++){
            ItemStack item=contents[i];
            if(item==null||item.getType().isAir()) continue;
            int slot=i==40?-106:i>=36?100+i-36:i;
            items.add("{\"slot\":"+slot+",\"id\":\""+escapeJson(item.getType().getKey().toString())+"\",\"count\":"+item.getAmount()+"}");
        }
        return "{\"uuid\":\""+player.getUniqueId()+"\",\"name\":\""+escapeJson(player.getName())+
            "\",\"health\":"+player.getHealth()+",\"foodLevel\":"+player.getFoodLevel()+",\"xpLevel\":"+player.getLevel()+
            ",\"xpProgress\":"+player.getExp()+",\"xpTotal\":"+player.getTotalExperience()+",\"items\":"+items+"}";
    }

    static Path playerFile(Path root, UUID uuid){
        String file=uuid+".dat";
        Path modern=root.resolve("players/data").resolve(file);
        return Files.isRegularFile(modern)?modern:root.resolve("playerdata").resolve(file);
    }

    private String readDatFile(Player player) {
        try {
            Path datPath=playerFile(worldRoot,player.getUniqueId());
            File f = datPath.toFile();
            if (!f.exists()) return null;

            byte[] bytes = Files.readAllBytes(datPath);
            return Base64.getEncoder().encodeToString(bytes);
        } catch (Exception e) {
            getLogger().warning("读取 " + player.getName() + " 的 .dat 失败: " + e.getMessage());
            return null;
        }
    }

    private int postJson(String urlStr, String json) throws Exception {
        return postJson(urlStr,json,apiKey);
    }

    private int postJson(String urlStr, String json, String key) throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-Server-ID", realm);
        conn.setRequestProperty("X-API-Key", key);
        conn.setDoOutput(true);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(json.getBytes(StandardCharsets.UTF_8));
            os.flush();
        }
        try{
            int status=conn.getResponseCode();
            if(status==200 && urlStr.equals(syncUrl)){
                try(InputStream in=conn.getInputStream()){
                    String result=new String(in.readNBytes(4096),StandardCharsets.UTF_8);
                    if(!result.contains("\"success\":true")||!result.matches("(?s).*\"synced\":[1-9][0-9]*.*"))
                        throw new IOException("网站未确认写入背包");
                }
            }
            return status;
        }finally{conn.disconnect();}
    }

    private String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    static List<String> completions(boolean admin,String[] args){
        if(args.length==0) return List.of();
        List<String> options=new ArrayList<>();
        if(args.length==1){
            options.addAll(List.of("bind","sync","prize","help"));
            if(admin) options.add("reload");
        }else if(args.length==2 && "prize".equalsIgnoreCase(args[0])){
            options.addAll(List.of("roll","get"));
        }
        String prefix=args[args.length-1].toLowerCase(Locale.ROOT);
        options.removeIf(option->!option.startsWith(prefix));
        return options;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender,Command command,String alias,String[] args){
        return completions(sender.hasPermission("webbind.reload"),args);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if(args.length==0 || "help".equalsIgnoreCase(args[0])){
            sender.sendMessage("§bWebBind §7· 北境线");
            sender.sendMessage("§f/wb bind <6位验证码> §7绑定网站账号");
            sender.sendMessage("§f/wb sync §7同步当前服务器背包");
            sender.sendMessage("§f/wb prize roll §7即时抽奖");
            sender.sendMessage("§f/wb prize get <8位兑换码> §7领取奖品");
            if(sender.hasPermission("webbind.reload")) sender.sendMessage("§f/wb reload §7重载配置");
            return true;
        }
        if (args.length == 1 && "reload".equalsIgnoreCase(args[0])) {
            if(!sender.hasPermission("webbind.reload")) {
                sender.sendMessage("§c没有重载权限");
                return true;
            }
            reloadConfig();
            if(!Objects.equals(realm,getConfig().getString("server-id","main")) || pending==null){
                sender.sendMessage("§e服务器标识变更或上报未启动，请重启服务器");
                return true;
            }
            apiUrl = getConfig().getString("api-url", "http://localhost:3000/api/game/confirm-verify");
            apiKey = getConfig().getString("api-key", "");
            syncUrl = getConfig().getString("sync-url", "http://localhost:3000/api/inventory/sync");
            syncInterval = Math.max(10, getConfig().getInt("sync-interval", 60));
            reportKey=apiKey;
            reportUrl=getConfig().getString("session-url",apiUrl.replace("/api/game/confirm-verify","/api/realms/session"));
            rewardBase=reportUrl.endsWith("/session")?reportUrl.substring(0,reportUrl.lastIndexOf('/')+1):null;
            sender.sendMessage("§a[WebBind] 配置已重载");
            sender.sendMessage("§7  API地址: " + apiUrl);
            sender.sendMessage("§7  同步间隔: " + syncInterval + "秒");
            getLogger().info("配置已重载 - API: " + apiUrl);
            return true;
        }

        if (!(sender instanceof Player)) {
            sender.sendMessage("§c该命令只能由玩家执行");
            return true;
        }

        Player player = (Player) sender;

        // /wb sync 或 /wb 同步 — 立即推送一次玩家 .dat 到 Web 端
        if (args.length == 1 && ("sync".equalsIgnoreCase(args[0]) || "同步".equals(args[0]))) {
            player.sendMessage("§e正在同步玩家数据到网站...");
            syncPlayerDat(player);
            return true;
        }

        if(args.length>=2 && "prize".equalsIgnoreCase(args[0])){
            boolean roll=args.length==2 && "roll".equalsIgnoreCase(args[1]);
            boolean redeem=args.length==3 && "get".equalsIgnoreCase(args[1]) && args[2].matches("[a-zA-Z0-9]{8}");
            if(roll||redeem){
                if(rewardBase==null) player.sendMessage("§c请先配置 WebBind 的奖励服务");
                else requestPrize(player,roll,roll?"":args[2]);
                return true;
            }
            player.sendMessage("§e/wb prize roll 或 /wb prize get <8位兑换码>");
            return true;
        }
        if (args.length != 2 || !"bind".equalsIgnoreCase(args[0])) {
            player.sendMessage("§c用法: /" + label + " bind <验证码> | sync | prize roll | prize get <兑换码> | reload");
            return true;
        }

        String code = args[1];
        if (!code.matches("\\d{6}")) {
            player.sendMessage("§c验证码格式错误，应为6位数字");
            return true;
        }

        player.sendMessage("§e正在验证...");

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                String urlStr = apiUrl
                    + "?code=" + URLEncoder.encode(code, "UTF-8")
                    + "&playerName=" + URLEncoder.encode(player.getName(), "UTF-8")
                    + "&uuid=" + URLEncoder.encode(player.getUniqueId().toString(), "UTF-8");

                URL urlObj = new URL(urlStr);
                HttpURLConnection conn = (HttpURLConnection) urlObj.openConnection();
                conn.setRequestMethod("GET");
                conn.setRequestProperty("X-Server-ID", realm);
        conn.setRequestProperty("X-API-Key", apiKey);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);

                int status = conn.getResponseCode();
                BufferedReader reader;
                if (status >= 200 && status < 300) {
                    reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                } else {
                    reader = new BufferedReader(new InputStreamReader(conn.getErrorStream(), StandardCharsets.UTF_8));
                }

                StringBuilder response = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    response.append(line);
                }
                reader.close();
                conn.disconnect();

                final String respStr = response.toString();
                getLogger().info("[绑定] HTTP " + status + " 响应: " + respStr);

                // 回到主线程处理 UI
                Bukkit.getScheduler().runTask(CTMCVerify.this, () -> {
                    if (respStr.contains("\"success\":true")) {
                        player.sendMessage("§a绑定成功！" + extractMessage(respStr));
                        // 绑定成功后立即同步一次玩家 .dat，让 Web 端立刻可看
                        player.sendMessage("§7  正在同步玩家数据...");
                        syncPlayerDat(player);
                    } else if (respStr.contains("\"error\"")) {
                        player.sendMessage("§c" + extractMessage(respStr));
                    } else {
                        player.sendMessage("§c验证失败，请重试");
                    }
                });
            } catch (Exception e) {
                getLogger().warning("验证请求失败: " + e.getMessage());
                Bukkit.getScheduler().runTask(CTMCVerify.this, () -> {
                    player.sendMessage("§c无法连接到验证服务器，请联系管理员");
                });
            }
        });
        return true;
    }

    private String extractMessage(String json) {
        if (json.contains("\"message\":\"")) {
            int s = json.indexOf("\"message\":\"") + 11;
            int e = json.indexOf("\"", s);
            if (e > s) return json.substring(s, e);
        }
        if (json.contains("\"error\":\"")) {
            int s = json.indexOf("\"error\":\"") + 9;
            int e = json.indexOf("\"", s);
            if (e > s) return json.substring(s, e);
        }
        return "未知响应";
    }

    private String extractJsonString(String json, String key) {
        String search = "\"" + key + "\":\"";
        if (json.contains(search)) {
            int s = json.indexOf(search) + search.length();
            // 处理转义字符
            StringBuilder result = new StringBuilder();
            for (int i = s; i < json.length(); i++) {
                char c = json.charAt(i);
                if (c == '"') break;
                if (c == '\\' && i + 1 < json.length()) {
                    char next = json.charAt(i + 1);
                    if (next == '"') { result.append('"'); i++; continue; }
                    if (next == '\\') { result.append('\\'); i++; continue; }
                    if (next == 'n') { result.append('\n'); i++; continue; }
                    if (next == '/') { result.append('/'); i++; continue; }
                }
                result.append(c);
            }
            return result.toString();
        }
        return null;
    }

    private int extractJsonInt(String json, String key) {
        String search = "\"" + key + "\":";
        if (json.contains(search)) {
            int s = json.indexOf(search) + search.length();
            int e = json.indexOf(",", s);
            if (e < 0) e = json.indexOf("}", s);
            if (e > s) {
                try {
                    return Integer.parseInt(json.substring(s, e).trim());
                } catch (NumberFormatException ignored) {}
            }
        }
        return 0;
    }
}




