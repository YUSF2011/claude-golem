CLAUDE GOLEM (Fabric 26.3, server side). Not compiled or tested yet.

1. Build: with JDK 25 and Gradle 9.7.1 run "gradle build" (or push this folder to GitHub
   and download the jar from the Actions tab). Jar is in build/libs.
2. Put the jar and Fabric API in the server's mods folder.
3. Get an API key at platform.claude.com (usage costs money). Save it in
   config/claude-golem.key. Never share it.
4. Op yourself, then:
   /claude prompt  - type a build request and press Start Build
   /claude menu    - stop, pause, resume, start again, flying, speed, build area
   Area: stand at one corner and use /claude pos1, then the opposite corner and
   /claude pos2 (include the height you want).
5. Black golem: python make_texture_pack.py <26.3 client jar> [logo.png]
   and add the zip as a resource pack. It recolors ALL oxidized copper golems.

Chats: saved in the world folder with no limit, until you press Delete This Chat.
New Chat starts another; My Chats reopens an old one.
Datapacks: Claude saves them in <world>/datapacks/claude_*. Deleting a chat keeps them.

Command blocks must be enabled on the server. Back up your world first.
