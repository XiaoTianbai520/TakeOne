import deepSeek from "./src/language/deepSeek";
import apiMart from "./src/media/apiMart.json";
import metaso from "./src/media/metaso.json";
import compshare from "./src/media/compshare.json";

export const languageProviders = [deepSeek] as const;
export const mediaProviders = [apiMart, metaso, compshare] as const;
