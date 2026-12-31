# Stillwave Audio · Forge Suite 1.2.1

Minecraft **26.4.1** · Fabric Loader **0.20.1** · Java **25**. Forge is the collection name. Choose **Fabric** in your launcher.

Press **U** to open the player. Add your own MP3, WAV, FLAC or Ogg Vorbis files to the instance’s `stillwave-music` folder. Play through headphones or link venue speakers to a DJ desk. No music is bundled.

Multiplayer shares track IDs, queue and playback state, timing, volume, speaker settings and availability. Nearby players can see the Minecraft names of listeners missing a track. Each listener needs their own copy with the same relative filename. Audio, filenames and local paths stay on your device.

Show other apps starts on. Linux can display embedded or local cover images and request cover art from supported Spotify and YouTube hosts over HTTPS without following redirects. Hear apps starts off. You can turn both options off in the player.

Includes JavaZoom JLayer 1.0.1 under LGPL-2.1-or-later. The license, corresponding source and relinking instructions are in `META-INF/licenses` in the mod.

Install the JAR and [Fabric API](https://modrinth.com/mod/fabric-api/version/PBs6hru1) in the mods folder of a fresh Fabric instance. Add the mod to the server for speaker sync.

Start a new world or use a backup. The public edition has separate block and item identifiers and does not migrate experimental builds.

The code and descriptions were developed with AI assistance.

## Build and relink

Use JDK 25 and Bash. Set `COMPILE` to the Java classpath of a Fabric Loom development project for the versions above, including the client classes, game libraries, Fabric Loader and Fabric API. Run `bash build.sh` and take the JAR from `dist/`.

The mod is MIT licensed. [JLayer](audio/lib/NOTICE.txt) is a separate LGPL library. You can replace `audio/lib/jlayer.jar` with a compatible build, update the corresponding sources and notices and run the same build command. See the [license](audio/lib/LGPL-2.1.txt).
