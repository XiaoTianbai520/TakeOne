import coast from "@/covers/coast.jpg";
import night from "@/covers/night.jpg";
import train from "@/covers/train.jpg";
import character from "./media/scene1.jpg";
import dusk from "./media/scene4.jpg";
import platform from "./media/scene5.jpg";
import video from "./media/clip2.mp4";
import lighthouse from "./media/clip4.mp4";
import station from "./media/clip5.mp4";
import waves from "./media/sea.wav";
import voice from "./media/line.wav";

export const covers = [coast, character, train, night, dusk, platform];
export const clips: Record<string, string> = {
  ...Object.fromEntries(covers.map((url, i) => ["scene" + i + ".jpg", url])),
  "clip2.mp4": video,
  "clip4.mp4": lighthouse,
  "clip5.mp4": station,
  "sea.wav": waves,
  "line.wav": voice,
};
