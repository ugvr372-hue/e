Color Drop (Fabric, Minecraft Java 26.3, Java 25)
Build: put these files over a copy of the Fabric example mod for 26.3, then run  gradlew build
Jar: build/libs/  ->  copy into .minecraft/mods together with Fabric API.
In game (cheats on not required): /colordrop start   and   /colordrop stop
Use a test world. The chunk backup is kept in memory, so a crash mid-round leaves the chunk broken.
