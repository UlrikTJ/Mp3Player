import base64
import ipaddress
import json
import os
import re
import secrets
import shutil
import socket
import tempfile
import threading
import urllib.parse
import urllib.request
import subprocess
import uuid
from typing import Annotated, Optional, List
import ytdlp_updater
ytdlp_updater.activate()  # has to come before yt-dlp is loaded
import yt_dlp
from fastapi import FastAPI, HTTPException, BackgroundTasks, Path, Query, UploadFile, File, Form, Request
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from pydantic import BaseModel, StringConstraints
from mutagen.mp3 import MP3
from mutagen.id3 import ID3, TIT2, TPE1, TALB, APIC

app = FastAPI(title="YouTube MP3 Downloader API", version="1.0.0")

def read_password() -> Optional[str]:
    """The password from MP3PLAYER_PASSWORD or password.txt; None when the server is open to everyone who can reach it."""
    password = os.environ.get("MP3PLAYER_PASSWORD", "").strip()
    if password:
        return password
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "password.txt")
    if not os.path.exists(path):
        return None
    with open(path, encoding="utf-8") as f:
        password = f.read().strip()
    if not password:
        raise RuntimeError("password.txt is empty. Write a password in it, or delete it to run without one.")
    return password

class Gatekeeper:
    """Lets only requests with the right password through, and counts those being answered. Any user name will do."""
    def __init__(self, app, password: Optional[str] = None):
        self.app = app
        self.password = password

    def is_allowed(self, scope) -> bool:
        if self.password is None:
            return True
        header = dict(scope["headers"]).get(b"authorization", b"")
        kind, _, value = header.partition(b" ")
        if kind.lower() != b"basic":
            return False
        try:
            given = base64.b64decode(value.strip(), validate=True).partition(b":")[2]
        except ValueError:
            return False
        return secrets.compare_digest(given, self.password.encode())

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        if not self.is_allowed(scope):
            response = JSONResponse({"detail": "Wrong or missing password"}, 401, {"WWW-Authenticate": 'Basic realm="Mp3Player"'})
            return await response(scope, receive, send)
        Gatekeeper.active += 1  # only ever changed by the event loop
        try:
            await self.app(scope, receive, send)
        finally:
            Gatekeeper.active -= 1

    active = 0

app.add_middleware(Gatekeeper, password=read_password())

TEMP_DIR = os.path.join(tempfile.gettempdir(), "mp3player_downloads")
os.makedirs(TEMP_DIR, exist_ok=True)

VIDEO_ID_PATTERN = r"^[A-Za-z0-9_-]{11}$"
VideoId = Annotated[str, StringConstraints(pattern=VIDEO_ID_PATTERN)]
VideoIdPath = Annotated[str, Path(pattern=VIDEO_ID_PATTERN)]

# YouTube needs a JavaScript challenge solver, which yt-dlp fetches on demand. Without it formats go missing.
YTDLP_REMOTE_COMPONENTS = [ytdlp_updater.REMOTE_COMPONENTS]

# Longer tracks are analysed up to here; their last section then runs to the end of the track.
MAX_ANALYSIS_SEC = 900.0

# One analysis at a time: two source separations do not fit in the memory of a 4 GB GPU.
analysis_lock = threading.Lock()

@app.on_event("startup")
def startup_cleanup():
    """Purge orphaned files from previous runs."""
    for f in os.listdir(TEMP_DIR):
        file_path = os.path.join(TEMP_DIR, f)
        try:
            if os.path.isfile(file_path) or os.path.islink(file_path):
                os.unlink(file_path)
            elif os.path.isdir(file_path):
                shutil.rmtree(file_path)
        except Exception as e:
            print(f"Error purging temp file {file_path}: {e}")
    ytdlp_updater.start(yt_dlp.version.__version__, lambda: Gatekeeper.active == 0)

def is_safe_url(url: str) -> bool:
    """Validate that the URL scheme is http(s) and does not point to internal/private/loopback/cloud metadata IPs."""
    try:
        parsed = urllib.parse.urlparse(url)
        if parsed.scheme not in ("http", "https"):
            return False
        hostname = parsed.hostname
        if not hostname:
            return False
        # Resolve hostname to IP
        for addr_info in socket.getaddrinfo(hostname, None):
            ip_str = addr_info[4][0]
            ip = ipaddress.ip_address(ip_str)
            if ip.is_loopback or ip.is_private or ip.is_link_local or ip.is_multicast or ip.is_reserved:
                return False
        return True
    except Exception:
        return False

class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Applies is_safe_url to every redirect too, so a public URL cannot lead to an internal address."""
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not is_safe_url(newurl):
            raise ValueError(f"Blocked redirect to unsafe URL: {newurl}")
        return super().redirect_request(req, fp, code, msg, headers, newurl)

safe_opener = urllib.request.build_opener(_SafeRedirectHandler)

def is_host(url: str, *domains: str) -> bool:
    """True when the URL's host is one of the domains or a subdomain of one."""
    try:
        host = (urllib.parse.urlparse(url).hostname or "").lower()
    except ValueError:
        return False
    return any(host == d or host.endswith("." + d) for d in domains)

def remove_temp_files(prefix: str):
    for f in os.listdir(TEMP_DIR):
        if f.startswith(prefix):
            try:
                os.remove(os.path.join(TEMP_DIR, f))
            except OSError as e:
                print(f"Error deleting file {f}: {e}")

try:
    from ytmusicapi import YTMusic
    ytm_client = YTMusic()
except Exception as e:
    print(f"Warning: Failed to initialize YTMusic: {e}")
    ytm_client = None

def parse_duration_seconds(duration_str: Optional[str]) -> int:
    if not duration_str:
        return 0
    try:
        parts = duration_str.split(":")
        if len(parts) == 2:
            return int(parts[0]) * 60 + int(parts[1])
        elif len(parts) == 3:
            return int(parts[0]) * 3600 + int(parts[1]) * 60 + int(parts[2])
    except Exception:
        pass
    return 0

def get_best_thumbnail(thumbnails: Optional[list], fallback_id: Optional[str] = None) -> str:
    if thumbnails and isinstance(thumbnails, list) and len(thumbnails) > 0:
        return thumbnails[-1].get("url", "")
    if fallback_id:
        return f"https://img.youtube.com/vi/{fallback_id}/0.jpg"
    return ""

class SearchResult(BaseModel):
    id: str
    title: str
    uploader: str
    duration: int
    thumbnail: str
    is_likely_music_video: bool = False
    album: Optional[str] = None
    is_studio_audio: bool = True

class ArtistSearchResult(BaseModel):
    id: str
    name: str
    thumbnail: Optional[str] = None
    subscribers: Optional[str] = None

class AlbumSummary(BaseModel):
    id: str
    title: str
    year: Optional[str] = None
    thumbnail: Optional[str] = None
    track_count: Optional[int] = None

class ArtistDetailResponse(BaseModel):
    id: str
    name: str
    description: Optional[str] = None
    thumbnail: Optional[str] = None
    top_songs: List[SearchResult] = []
    albums: List[AlbumSummary] = []
    singles: List[AlbumSummary] = []

class AlbumDetailResponse(BaseModel):
    id: str
    title: str
    artist: Optional[str] = None
    year: Optional[str] = None
    thumbnail: Optional[str] = None
    track_count: int = 0
    tracks: List[SearchResult] = []

class ImportPlaylistUrlRequest(BaseModel):
    url: str

class ImportTrackItem(BaseModel):
    title: str
    artist: str
    album: Optional[str] = None
    duration_sec: Optional[int] = None
    thumbnail: Optional[str] = None

class ImportPlaylistUrlResponse(BaseModel):
    title: str
    author: Optional[str] = None
    thumbnail: Optional[str] = None
    track_count: int
    total_count: Optional[int] = None  # songs in the playlist itself; more than track_count when some are missing
    tracks: List[ImportTrackItem]

class LyricLine(BaseModel):
    time_ms: int
    text: str

class LyricsResponse(BaseModel):
    is_synced: bool
    lines: List[LyricLine]
    source: str

class StreamRequest(BaseModel):
    video_id: VideoId

class StreamResponse(BaseModel):
    stream_url: str
    title: str
    duration: int

class DownloadRequest(BaseModel):
    video_id: VideoId
    title: Optional[str] = None
    artist: Optional[str] = None
    album: Optional[str] = "YouTube Downloads"
    thumbnail_url: Optional[str] = None

class SongSectionDto(BaseModel):
    index: int
    label: str
    start_ms: int
    end_ms: int
    type: str # INTRO, VERSE, CHORUS, BRIDGE, INSTRUMENTAL, OUTRO
    singer_id: Optional[int] = None
    singer_name: Optional[str] = None
    voice: Optional[str] = None # how loud the voice is, a digit (0-9) for every 50 ms of the song; None if unknown

class AnalyzeStructureRequest(BaseModel):
    video_id: Optional[str] = None
    stream_url: Optional[str] = None
    title: Optional[str] = "Unknown Track"
    duration_ms: Optional[int] = 180000
    min_segment_sec: Optional[float] = 10.0
    deep_analysis: Optional[bool] = False

class SongStructureResponse(BaseModel):
    title: str
    duration_ms: int
    bpm: float
    sections: List[SongSectionDto]
    is_ai_analyzed: bool = True
    tier_used: Optional[str] = None


def cleanup_files(file_paths: List[str]):
    """Background task to delete temporary files after download."""
    for path in file_paths:
        try:
            if os.path.exists(path):
                os.remove(path)
        except Exception as e:
            print(f"Error deleting file {path}: {e}")

@app.get("/")
def read_root():
    return {
        "status": "running", 
        "ffmpeg_available": shutil.which("ffmpeg") is not None,
        "ytmusic_available": ytm_client is not None,
        "ytdlp_version": yt_dlp.version.__version__
    }

def is_music_video_title(title: str) -> bool:
    lowered = title.lower()
    keywords = ["official video", "music video", "m/v", "mv", "visualizer", "short film", "directed by", "full video", "lyric video"]
    # Whole words only: "mv" must not match inside other words
    return any(re.search(rf"(?<!\w){re.escape(kw)}(?!\w)", lowered) for kw in keywords)

@app.get("/search", response_model=List[SearchResult])
def search_youtube(q: str = Query(..., description="Search query"), filter: Optional[str] = Query("songs", description="Filter: songs, videos, all")):
    if not q:
        raise HTTPException(status_code=400, detail="Search query cannot be empty")
    
    # Priority 1: Use YTMusic for pure official studio audio tracks
    if ytm_client is not None and filter in ("songs", "pure"):
        try:
            ytm_results = ytm_client.search(q, filter="songs")
            if ytm_results:
                parsed_results = []
                for item in ytm_results[:15]:
                    vid = item.get("videoId")
                    if not vid:
                        continue
                    title = item.get("title") or "Unknown Title"
                    artists_list = item.get("artists", [])
                    uploader = ", ".join([a.get("name", "") for a in artists_list if a.get("name")]) if artists_list else (item.get("author") or "Unknown Artist")
                    album_obj = item.get("album") or {}
                    album_name = album_obj.get("name") if isinstance(album_obj, dict) else None
                    duration = item.get("duration_seconds") or parse_duration_seconds(item.get("duration"))
                    thumb = get_best_thumbnail(item.get("thumbnails"), vid)

                    parsed_results.append(SearchResult(
                        id=vid,
                        title=title,
                        uploader=uploader,
                        duration=int(duration),
                        thumbnail=thumb,
                        is_likely_music_video=False,
                        album=album_name,
                        is_studio_audio=True
                    ))
                if parsed_results:
                    return parsed_results
        except Exception as e:
            print(f"YTMusic search failed, falling back to yt-dlp: {e}")

    # Priority 2: yt-dlp fallback
    ydl_opts = {
        'skip_download': True,
        'quiet': True,
        'extract_flat': True,
        'socket_timeout': 15,
    }
    
    results = []
    search_query = f"ytsearch12:{q}"
    
    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(search_query, download=False)
            if 'entries' in info:
                for entry in info['entries']:
                    if not entry:
                        continue
                    video_id = entry.get('id') or entry.get('url')
                    if not video_id:
                        continue
                    
                    thumbnail = entry.get('thumbnail')
                    if not thumbnail:
                        thumbnail = f"https://img.youtube.com/vi/{video_id}/0.jpg"
                    
                    title = entry.get('title') or "Unknown Title"
                    is_mv = is_music_video_title(title)

                    results.append(SearchResult(
                        id=video_id,
                        title=title,
                        uploader=entry.get('uploader') or entry.get('channel') or "Unknown Uploader",
                        duration=int(entry.get('duration') or 0),
                        thumbnail=thumbnail,
                        is_likely_music_video=is_mv,
                        album=None,
                        is_studio_audio=not is_mv
                    ))
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Search failed: {str(e)}")
        
    return results

@app.get("/search/artists", response_model=List[ArtistSearchResult])
def search_artists(q: str = Query(..., description="Artist search query")):
    if not q:
        raise HTTPException(status_code=400, detail="Search query cannot be empty")
    
    if ytm_client is None:
        raise HTTPException(status_code=503, detail="Artist search service is currently unavailable")
    
    try:
        results = ytm_client.search(q, filter="artists")
        artists = []
        for item in results[:10]:
            browse_id = item.get("browseId")
            artist_name = item.get("artist")
            if not browse_id or not artist_name:
                continue
            thumb = get_best_thumbnail(item.get("thumbnails"))
            artists.append(ArtistSearchResult(
                id=browse_id,
                name=artist_name,
                thumbnail=thumb,
                subscribers=item.get("subscribers")
            ))
        return artists
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Artist search failed: {str(e)}")

@app.get("/artist/{browse_id}", response_model=ArtistDetailResponse)
def get_artist_discography(browse_id: str):
    if ytm_client is None:
        raise HTTPException(status_code=503, detail="Artist discography service is currently unavailable")
    
    try:
        data = ytm_client.get_artist(browse_id)
        artist_name = data.get("name") or "Unknown Artist"
        desc = data.get("description")
        thumb = get_best_thumbnail(data.get("thumbnails"))

        # Top Songs
        top_songs = []
        songs_data = data.get("songs", {}).get("results", [])
        for s in songs_data[:10]:
            vid = s.get("videoId")
            if not vid:
                continue
            title = s.get("title") or "Unknown Title"
            s_artists = s.get("artists", [])
            uploader = ", ".join([a.get("name", "") for a in s_artists if a.get("name")]) if s_artists else artist_name
            album_obj = s.get("album") or {}
            album_name = album_obj.get("name") if isinstance(album_obj, dict) else None
            duration = s.get("duration_seconds") or parse_duration_seconds(s.get("duration"))
            s_thumb = get_best_thumbnail(s.get("thumbnails"), vid)
            top_songs.append(SearchResult(
                id=vid,
                title=title,
                uploader=uploader,
                duration=int(duration),
                thumbnail=s_thumb,
                is_likely_music_video=False,
                album=album_name,
                is_studio_audio=True
            ))

        # Albums
        albums = []
        albums_data = data.get("albums", {}).get("results", [])
        for a in albums_data:
            alb_id = a.get("browseId")
            if not alb_id:
                continue
            albums.append(AlbumSummary(
                id=alb_id,
                title=a.get("title") or "Untitled Album",
                year=str(a.get("year")) if a.get("year") else None,
                thumbnail=get_best_thumbnail(a.get("thumbnails"))
            ))

        # Singles & EPs
        singles = []
        singles_data = data.get("singles", {}).get("results", [])
        for s in singles_data:
            s_id = s.get("browseId")
            if not s_id:
                continue
            singles.append(AlbumSummary(
                id=s_id,
                title=s.get("title") or "Untitled Single",
                year=str(s.get("year")) if s.get("year") else None,
                thumbnail=get_best_thumbnail(s.get("thumbnails"))
            ))

        return ArtistDetailResponse(
            id=browse_id,
            name=artist_name,
            description=desc,
            thumbnail=thumb,
            top_songs=top_songs,
            albums=albums,
            singles=singles
        )
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Failed to fetch artist details: {str(e)}")

@app.get("/album/{browse_id}", response_model=AlbumDetailResponse)
def get_album_tracks(browse_id: str):
    if ytm_client is None:
        raise HTTPException(status_code=503, detail="Album service is currently unavailable")
    
    try:
        data = ytm_client.get_album(browse_id)
        title = data.get("title") or "Unknown Album"
        artists_list = data.get("artists", [])
        artist_name = ", ".join([a.get("name", "") for a in artists_list if a.get("name")]) if artists_list else "Unknown Artist"
        year = str(data.get("year")) if data.get("year") else None
        thumb = get_best_thumbnail(data.get("thumbnails"))
        
        tracks = []
        raw_tracks = data.get("tracks", [])
        for t in raw_tracks:
            vid = t.get("videoId")
            if not vid:
                continue
            track_title = t.get("title") or "Unknown Title"
            t_artists = t.get("artists", [])
            t_uploader = ", ".join([a.get("name", "") for a in t_artists if a.get("name")]) if t_artists else artist_name
            duration = t.get("duration_seconds") or parse_duration_seconds(t.get("duration"))
            t_thumb = get_best_thumbnail(t.get("thumbnails")) or thumb

            tracks.append(SearchResult(
                id=vid,
                title=track_title,
                uploader=t_uploader,
                duration=int(duration),
                thumbnail=t_thumb,
                is_likely_music_video=False,
                album=title,
                is_studio_audio=True
            ))

        return AlbumDetailResponse(
            id=browse_id,
            title=title,
            artist=artist_name,
            year=year,
            thumbnail=thumb,
            track_count=len(tracks),
            tracks=tracks
        )
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Failed to fetch album tracks: {str(e)}")

SPOTIFY_EMBED_LIMIT = 100  # the embedded player never lists more songs than this

def spotify_song_count(item_type: str, item_id: str) -> Optional[int]:
    """How many songs a playlist or album says it has, or None if the page does not tell."""
    try:
        # Browsers get a page that is filled in by a script; other clients get one with the facts in its header
        req = urllib.request.Request(f"https://open.spotify.com/{item_type}/{item_id}", headers={'User-Agent': 'Mozilla/5.0'})
        with urllib.request.urlopen(req, timeout=12) as resp:
            page = resp.read().decode('utf-8', errors='replace')
        m = re.search(r'<meta (?:name|property)="music:song_count" content="(\d+)"', page)
        return int(m.group(1)) if m else None
    except Exception as e:
        print(f"[Spotify] Song count not available: {e}")
        return None

@app.post("/playlist/import-url", response_model=ImportPlaylistUrlResponse)
def import_playlist_from_url(request: ImportPlaylistUrlRequest):
    url = request.url.strip()
    if not url:
        raise HTTPException(status_code=400, detail="Playlist URL cannot be empty")

    if "://" not in url and re.match(r'(?:[\w-]+\.)+[a-z]+/', url):
        url = f"https://{url}" # pasted without the scheme

    # 1. Spotify (Playlists and Albums)
    if is_host(url, "spotify.com"):
        m = re.search(r'spotify\.com/(?:intl-[a-z-]+/)?(?:embed/)?(playlist|album)/([a-zA-Z0-9]+)', url)
        if not m:
            raise HTTPException(status_code=400, detail="Invalid Spotify playlist or album URL. Must be like https://open.spotify.com/playlist/... or /album/...")
        item_type, item_id = m.group(1), m.group(2)
        embed_url = f"https://open.spotify.com/embed/{item_type}/{item_id}"
        try:
            req = urllib.request.Request(embed_url, headers={
                'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36'
            })
            with urllib.request.urlopen(req, timeout=12) as resp:
                html = resp.read().decode('utf-8')
            match = re.search(r'<script id="__NEXT_DATA__" type="application/json">(.*?)</script>', html)
            if not match:
                raise HTTPException(status_code=502, detail="Failed to parse Spotify embed data")
            data = json.loads(match.group(1))
            entity = data.get('props', {}).get('pageProps', {}).get('state', {}).get('data', {}).get('entity', {})
            title = entity.get('name') or entity.get('title') or f"Spotify {item_type.capitalize()}"
            author = entity.get('subtitle') or (entity.get('owner') or {}).get('name') or "Spotify"
            cover = None
            if entity.get('coverArt', {}).get('sources'):
                cover = entity['coverArt']['sources'][0].get('url')
            elif entity.get('visualIdentity', {}).get('image'):
                images = entity['visualIdentity']['image']
                cover = images[-1].get('url') if images else None
            
            raw_tracks = entity.get('trackList', [])
            tracks = []
            for t in raw_tracks:
                t_title = t.get('title') or t.get('name')
                if not t_title:
                    continue
                t_artist = t.get('subtitle') or author or "Unknown Artist"
                dur_ms = t.get('duration', 0)
                tracks.append(ImportTrackItem(
                    title=t_title,
                    artist=t_artist,
                    album=title if item_type == "album" else None,
                    duration_sec=int(dur_ms / 1000) if dur_ms else None,
                    thumbnail=cover
                ))
            return ImportPlaylistUrlResponse(
                title=title,
                author=author,
                thumbnail=cover,
                track_count=len(tracks),
                total_count=spotify_song_count(item_type, item_id) if len(raw_tracks) >= SPOTIFY_EMBED_LIMIT else len(raw_tracks),
                tracks=tracks
            )
        except HTTPException:
            raise
        except Exception as e:
            raise HTTPException(status_code=500, detail=f"Failed to import Spotify playlist: {str(e)}")

    # 2. YouTube / YouTube Music
    # Only the playlist id is used from here on, so the server never opens an arbitrary URL
    m_yt = re.search(r'[?&]list=([a-zA-Z0-9_-]+)', url) if is_host(url, "youtube.com", "youtu.be") else None
    playlist_id = m_yt.group(1) if m_yt else (url if re.fullmatch(r'[a-zA-Z0-9_-]{10,}', url) else None)
    if playlist_id:
        if ytm_client is not None:
            try:
                pl = ytm_client.get_playlist(playlist_id, limit=None)
                pl_title = pl.get('title') or "YouTube Playlist"
                author_data = pl.get('author')
                author = author_data.get('name') if isinstance(author_data, dict) else (
                    author_data[0].get('name') if isinstance(author_data, list) and author_data else "YouTube"
                )
                thumb = get_best_thumbnail(pl.get('thumbnails'))
                tracks = []
                for t in pl.get('tracks', []):
                    t_title = t.get('title')
                    if not t_title:
                        continue
                    artists = ", ".join([a.get('name', '') for a in t.get('artists', []) if a.get('name')])
                    tracks.append(ImportTrackItem(
                        title=t_title,
                        artist=artists or author or "Unknown Artist",
                        album=(t.get('album') or {}).get('name'),
                        duration_sec=t.get('duration_seconds'),
                        thumbnail=get_best_thumbnail(t.get('thumbnails')) or thumb
                    ))
                if tracks:
                    return ImportPlaylistUrlResponse(
                        title=pl_title,
                        author=author,
                        thumbnail=thumb,
                        track_count=len(tracks),
                        tracks=tracks
                    )
            except Exception as e:
                print(f"YTM get_playlist failed: {e}. Trying yt-dlp fallback...")

        # yt-dlp fallback for generic YouTube playlists
        try:
            ydl_opts = {'extract_flat': True, 'quiet': True, 'socket_timeout': 15}
            target_url = f"https://www.youtube.com/playlist?list={playlist_id}"
            with yt_dlp.YoutubeDL(ydl_opts) as ydl:
                res = ydl.extract_info(target_url, download=False)
                pl_title = res.get('title') or "YouTube Playlist"
                author = res.get('uploader') or "YouTube"
                tracks = []
                for e in res.get('entries', []):
                    if not e or not e.get('title'):
                        continue
                    tracks.append(ImportTrackItem(
                        title=e.get('title'),
                        artist=e.get('uploader') or author or "Unknown Artist",
                        album=None,
                        duration_sec=int(e.get('duration', 0)) if e.get('duration') else None,
                        thumbnail=get_best_thumbnail(e.get('thumbnails'))
                    ))
                return ImportPlaylistUrlResponse(
                    title=pl_title,
                    author=author,
                    thumbnail=get_best_thumbnail(res.get('thumbnails')),
                    track_count=len(tracks),
                    tracks=tracks
                )
        except Exception as e:
            raise HTTPException(status_code=500, detail=f"Failed to import YouTube playlist: {str(e)}")

    raise HTTPException(status_code=400, detail="Unsupported playlist URL. Please provide a valid Spotify or YouTube playlist URL.")

@app.get("/lyrics", response_model=LyricsResponse)
def get_lyrics(
    title: str = Query(..., description="Track title"),
    artist: Optional[str] = Query("", description="Artist name"),
    duration: Optional[int] = Query(None, description="Track duration in seconds"),
    video_id: Optional[str] = Query(None, description="YouTube Video ID")
):
    headers = {'User-Agent': 'Mp3Player/2.0 (https://github.com/UlrikTJ/Mp3Player)'}
    
    # 1. Query LRCLIB direct get
    params = {'track_name': title, 'artist_name': artist or ""}
    if duration:
        params['duration'] = int(duration)
    
    def parse_lrc_lines(synced_text: str) -> List[LyricLine]:
        parsed = []
        for line in synced_text.split('\n'):
            # A repeated line carries several timestamps: [00:10.00][01:20.50]Text
            m = re.match(r'^((?:\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?\]\s*)+)(.*)$', line.strip())
            if not m:
                continue
            text = m.group(2).strip()
            for mins, secs, fraction in re.findall(r'\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]', m.group(1)):
                time_ms = int(mins) * 60000 + int(secs) * 1000 + int(fraction.ljust(3, '0') if fraction else 0)
                parsed.append(LyricLine(time_ms=time_ms, text=text))
        return sorted(parsed, key=lambda l: l.time_ms)

    def is_same_recording(item: dict) -> bool:
        """Lyrics timed for another version of the song would run out of sync."""
        return not duration or not item.get('duration') or abs(item['duration'] - duration) <= 5

    try:
        url = f"https://lrclib.net/api/get?{urllib.parse.urlencode(params)}"
        req = urllib.request.Request(url, headers=headers)
        with urllib.request.urlopen(req, timeout=5) as resp:
            data = json.loads(resp.read().decode('utf-8'))
            if data.get('syncedLyrics'):
                lines = parse_lrc_lines(data['syncedLyrics'])
                if lines:
                    return LyricsResponse(is_synced=True, lines=lines, source="lrclib")
            elif data.get('plainLyrics'):
                plain = [LyricLine(time_ms=0, text=l.strip()) for l in data['plainLyrics'].split('\n') if l.strip()]
                return LyricsResponse(is_synced=False, lines=plain, source="lrclib_plain")
    except Exception as e:
        print(f"LRCLIB get failed: {e}")

    # 2. Query LRCLIB search fallback
    try:
        search_query = f"{artist} {title}".strip()
        search_url = f"https://lrclib.net/api/search?q={urllib.parse.quote(search_query)}"
        req = urllib.request.Request(search_url, headers=headers)
        with urllib.request.urlopen(req, timeout=5) as resp:
            items = json.loads(resp.read().decode('utf-8'))
            if items:
                for item in items[:10]:
                    if item.get('syncedLyrics') and is_same_recording(item):
                        lines = parse_lrc_lines(item['syncedLyrics'])
                        if lines:
                            return LyricsResponse(is_synced=True, lines=lines, source="lrclib_search")
                # Plain fallback from search
                if items[0].get('plainLyrics'):
                    plain = [LyricLine(time_ms=0, text=l.strip()) for l in items[0]['plainLyrics'].split('\n') if l.strip()]
                    return LyricsResponse(is_synced=False, lines=plain, source="lrclib_plain")
    except Exception as e:
        print(f"LRCLIB search failed: {e}")

    # 3. YouTube Music lyrics fallback
    if video_id and ytm_client is not None:
        try:
            watch = ytm_client.get_watch_playlist(videoId=video_id)
            lyrics_id = watch.get('lyrics')
            if lyrics_id:
                ytm_lrc = ytm_client.get_lyrics(lyrics_id)
                text = ytm_lrc.get('lyrics', '')
                if text:
                    plain = [LyricLine(time_ms=0, text=l.strip()) for l in text.split('\n') if l.strip()]
                    return LyricsResponse(is_synced=False, lines=plain, source="ytmusic")
        except Exception as e:
            print(f"YTM lyrics fallback failed: {e}")

    return LyricsResponse(is_synced=False, lines=[], source="none")

@app.get("/radio/{video_id}", response_model=List[SearchResult])
def get_song_radio(video_id: VideoIdPath):
    if ytm_client is None:
        raise HTTPException(status_code=503, detail="Radio service is currently unavailable")
    try:
        radio = ytm_client.get_watch_playlist(videoId=video_id, limit=50)
        tracks = []
        for t in radio.get('tracks', []):
            vid = t.get('videoId')
            if not vid or vid == video_id:
                continue
            title = t.get('title') or "Unknown Title"
            artists_list = t.get('artists', [])
            uploader = ", ".join([a.get('name', '') for a in artists_list if a.get('name')]) if artists_list else "Unknown Artist"
            album_name = (t.get('album') or {}).get('name')
            length_str = t.get('length')
            duration = parse_duration_seconds(length_str)
            thumb = get_best_thumbnail(t.get('thumbnails'), vid)
            tracks.append(SearchResult(
                id=vid,
                title=title,
                uploader=uploader,
                duration=duration,
                thumbnail=thumb,
                is_likely_music_video=False,
                album=album_name,
                is_studio_audio=True
            ))
        return tracks
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Failed to generate radio: {str(e)}")

@app.post("/stream", response_model=StreamResponse)
def get_stream_url(request: StreamRequest, req: Request):
    video_url = f"https://www.youtube.com/watch?v={request.video_id}"
    
    ydl_opts = {
        'format': 'bestaudio/best',
        'skip_download': True,
        'quiet': True,
        'remote_components': YTDLP_REMOTE_COMPONENTS,
        'socket_timeout': 15,
    }
    
    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(video_url, download=False)
            base_url = str(req.base_url).rstrip('/')
            proxied_url = f"{base_url}/stream-audio/{request.video_id}"
            return StreamResponse(
                stream_url=proxied_url,
                title=info.get('title') or "Unknown Title",
                duration=int(info.get('duration') or 0)
            )
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Failed to get stream URL: {str(e)}")

@app.get("/stream-audio/{video_id}")
def stream_audio_proxy(video_id: VideoIdPath):
    video_url = f"https://www.youtube.com/watch?v={video_id}"
    ytdlp, ytdlp_env = ytdlp_updater.command()
    cmd = [
        *ytdlp,
        "-f", "bestaudio/best",
        "-o", "-",
        "--quiet",
        video_url
    ]
    try:
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=65536, env=ytdlp_env)
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Streaming proxy failed: {str(e)}")

    def stop():
        proc.kill()
        proc.stdout.close()
        proc.wait() # without this every stream leaves a zombie process behind

    # Wait for the first bytes, so an unavailable video is an error instead of an empty song
    first_chunk = proc.stdout.read1(65536)
    if not first_chunk:
        stop()
        raise HTTPException(status_code=502, detail="YouTube did not deliver any audio for this video")

    def iterfile():
        try:
            chunk = first_chunk
            while chunk:
                yield chunk
                chunk = proc.stdout.read1(65536)
        finally:
            stop()

    media_type = "audio/mp4" if first_chunk[4:8] == b"ftyp" else "audio/webm"
    return StreamingResponse(iterfile(), media_type=media_type)

def measure_ebu_r128(file_path: str) -> float:
    """Measures integrated loudness (LUFS) with ffmpeg and returns recommended gain adjustment (dB) to hit -14 LUFS."""
    try:
        cmd = ['ffmpeg', '-nostats', '-i', file_path, '-filter_complex', 'ebur128=peak=true', '-f', 'null', '-']
        res = subprocess.run(cmd, stderr=subprocess.PIPE, text=True, errors='replace', timeout=60)
        match = re.search(r'Integrated loudness:\s+I:\s+([-\d.]+)\s+LUFS', res.stderr)
        if match:
            lufs = float(match.group(1))
            gain_db = -14.0 - lufs
            # Clamp between -12dB and +12dB to prevent extreme distortion
            return max(-12.0, min(12.0, gain_db))
    except Exception as e:
        print(f"Error measuring EBU R128: {e}")
    return 0.0

@app.post("/download")
def download_mp3(request: DownloadRequest, background_tasks: BackgroundTasks):
    video_id = request.video_id
    video_url = f"https://www.youtube.com/watch?v={video_id}"
    
    unique_id = str(uuid.uuid4())
    temp_download_tmpl = os.path.join(TEMP_DIR, f"{unique_id}.%(ext)s")
    expected_mp3_path = os.path.join(TEMP_DIR, f"{unique_id}.mp3")
    
    ydl_opts = {
        'format': 'bestaudio/best',
        'outtmpl': temp_download_tmpl,
        'quiet': True,
        'noplaylist': True,
        'remote_components': YTDLP_REMOTE_COMPONENTS,
        'socket_timeout': 15,
        'postprocessors': [{
            'key': 'FFmpegExtractAudio',
            'preferredcodec': 'mp3',
            'preferredquality': '192',
        }],
    }
    
    # 1. Download and convert to MP3
    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(video_url, download=True)
            # Gather fallbacks from video metadata if request fields are empty
            resolved_title = request.title or info.get('title') or "Unknown Song"
            resolved_artist = request.artist or info.get('uploader') or info.get('channel') or "Unknown Artist"
            resolved_thumb_url = request.thumbnail_url
            if not resolved_thumb_url and 'thumbnails' in info:
                thumbnails = info.get('thumbnails', [])
                if thumbnails:
                    resolved_thumb_url = thumbnails[-1].get('url') # Get highest quality
    except Exception as e:
        remove_temp_files(unique_id)
        raise HTTPException(status_code=500, detail=f"YouTube download failed: {str(e)}")

    if not os.path.exists(expected_mp3_path):
        remove_temp_files(unique_id)
        raise HTTPException(status_code=500, detail="Conversion to MP3 failed (file not found)")

    # 2. Download Album Art if available (SSRF protected)
    temp_cover_path = None
    cover_mime = 'image/jpeg'
    if resolved_thumb_url:
        if is_safe_url(resolved_thumb_url):
            try:
                temp_cover_path = os.path.join(TEMP_DIR, f"{unique_id}_cover.jpg")
                req = urllib.request.Request(
                    resolved_thumb_url,
                    headers={'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64)'}
                )
                with safe_opener.open(req, timeout=10) as response, open(temp_cover_path, 'wb') as out_file:
                    if response.headers.get_content_maintype() == 'image':
                        cover_mime = response.headers.get_content_type()
                    shutil.copyfileobj(response, out_file)
            except Exception as e:
                print(f"Failed to fetch thumbnail: {e}")
                temp_cover_path = None
        else:
            print(f"Blocked unsafe or private thumbnail URL: {resolved_thumb_url}")

    # 3. Add ID3 Metadata
    try:
        audio = MP3(expected_mp3_path, ID3=ID3)
        if audio.tags is None:
            audio.add_tags()
        
        # Add basic info
        audio.tags.add(TIT2(encoding=3, text=resolved_title))
        audio.tags.add(TPE1(encoding=3, text=resolved_artist))
        if request.album:
            audio.tags.add(TALB(encoding=3, text=request.album))
            
        # Add cover art
        if temp_cover_path and os.path.exists(temp_cover_path):
            with open(temp_cover_path, "rb") as f:
                audio.tags.add(
                    APIC(
                        encoding=3,
                        mime=cover_mime,
                        type=3, # front cover
                        desc='Cover',
                        data=f.read()
                    )
                )
        audio.save()
    except Exception as e:
        print(f"Error tagging MP3 metadata: {e}")
        # We proceed even if tagging fails, so the user still gets the file

    try:
        # 4. Schedule cleanup of temp files
        files_to_cleanup = [expected_mp3_path]
        if temp_cover_path:
            files_to_cleanup.append(temp_cover_path)
        background_tasks.add_task(cleanup_files, files_to_cleanup)
    
        # 5. Measure EBU R128 loudness and serve the file
        gain_db = measure_ebu_r128(expected_mp3_path)
        safe_filename = "".join(c for c in resolved_title if c.isalnum() or c in (' ', '_', '-')).strip() or "song"
        return FileResponse(
            path=expected_mp3_path,
            media_type="audio/mpeg",
            filename=f"{safe_filename}.mp3",
            headers={
                "X-ReplayGain-Db": f"{gain_db:.2f}",
                "Access-Control-Expose-Headers": "X-ReplayGain-Db, Content-Disposition"
            }
        )
    except Exception as e:
        cleanup_files([expected_mp3_path] + ([temp_cover_path] if temp_cover_path else []))
        raise e

def _generate_procedural_sections(total_duration_ms: int, bpm: float = 120.0) -> List[SongSectionDto]:
    """Fallback generator based on 4/4 musical bar structures (8/16 bar phrases) scaled to track duration."""
    bar_ms = (60.0 / max(60.0, min(180.0, bpm))) * 4.0 * 1000.0
    
    # Standard template ratios
    template = [
        ("Intro", "INTRO", 8),
        ("Verse 1", "VERSE", 16, 1, "Artist 1"),
        ("Chorus 1", "CHORUS", 16, 1, "Artist 1"),
        ("Verse 2", "VERSE", 16, 2, "Artist 2"),
        ("Chorus 2", "CHORUS", 16, 1, "Artist 1 & 2"),
        ("Bridge", "BRIDGE", 12, None, None),
        ("Chorus 3", "CHORUS", 16, 1, "Artist 1"),
        ("Outro", "OUTRO", 8, None, None)
    ]
    
    total_template_bars = sum(item[2] for item in template)
    scale = (total_duration_ms / (total_template_bars * bar_ms)) if total_duration_ms > 30000 else 1.0
    
    sections = []
    current_ms = 0
    for idx, item in enumerate(template):
        label = item[0]
        stype = item[1]
        bars = item[2]
        singer_id = item[3] if len(item) > 3 else None
        singer_name = item[4] if len(item) > 4 else None
        
        duration = int(bars * bar_ms * scale)
        end_ms = min(total_duration_ms, current_ms + duration)
        if idx == len(template) - 1:
            end_ms = total_duration_ms
            
        if end_ms > current_ms:
            sections.append(SongSectionDto(
                index=idx,
                label=label,
                start_ms=current_ms,
                end_ms=end_ms,
                type=stype,
                singer_id=singer_id,
                singer_name=singer_name
            ))
            current_ms = end_ms
            
    return sections

def _analyze_audio_structure(
    audio_target: str,
    title: str,
    fallback_duration_ms: int,
    force_deep: bool = False,
    min_segment_sec: float = 10.0
) -> Optional[SongStructureResponse]:
    try:
        from segmentation_engine import get_audio_duration_ms, segment_audio_smart
        
        with analysis_lock:
            raw_sections, bpm, tier_used = segment_audio_smart(
                audio_path=audio_target,
                max_duration_sec=MAX_ANALYSIS_SEC,
                force_deep=force_deep,
                min_segment_sec=min_segment_sec
            )
        
        if raw_sections:
            # Never cut off the part of a very long track that was not analysed
            raw_sections[-1]["end_ms"] = max(raw_sections[-1]["end_ms"], get_audio_duration_ms(audio_target))
            total_dur_ms = raw_sections[-1]["end_ms"] if raw_sections else fallback_duration_ms
            sections_dto = [
                SongSectionDto(
                    index=s["index"],
                    label=s["label"],
                    start_ms=s["start_ms"],
                    end_ms=s["end_ms"],
                    type=s.get("type", "VERSE"),
                    singer_id=s.get("singer_id"),
                    singer_name=s.get("singer_name"),
                    voice=s.get("voice")
                )
                for s in raw_sections
            ]
            return SongStructureResponse(
                title=title,
                duration_ms=total_dur_ms,
                bpm=round(bpm, 1),
                sections=sections_dto,
                is_ai_analyzed=True,
                tier_used=tier_used
            )
    except Exception as e:
        print(f"Error in smart segmentation: {e}")
    finally:
        import gc
        gc.collect()
        try:
            import torch
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
        except ImportError:
            pass
    return None

def _analyze_audio_with_librosa(audio_target: str, title: str, fallback_duration_ms: int) -> Optional[SongStructureResponse]:
    """Backwards-compatible wrapper calling the new smart segmentation engine."""
    return _analyze_audio_structure(audio_target, title, fallback_duration_ms, force_deep=False)

@app.post("/analyze-structure", response_model=SongStructureResponse)
def analyze_structure(request: AnalyzeStructureRequest):
    total_duration_ms = request.duration_ms or 180000
    title = request.title or "Unknown Track"
    min_seg = request.min_segment_sec or 10.0
    deep = bool(request.deep_analysis)
    
    unique_id = f"analyze_{uuid.uuid4()}"
    temp_download_tmpl = os.path.join(TEMP_DIR, f"{unique_id}.%(ext)s")
    temp_mp3 = os.path.join(TEMP_DIR, f"{unique_id}.mp3")

    target = None
    if request.video_id and re.match(VIDEO_ID_PATTERN, request.video_id):
        target = f"https://www.youtube.com/watch?v={request.video_id}"
    elif request.stream_url and (m := re.search(r"/stream-audio/([A-Za-z0-9_-]{11})(?:$|[?#])", request.stream_url)):
        target = f"https://www.youtube.com/watch?v={m.group(1)}"
    elif request.stream_url and is_host(request.stream_url, "youtube.com", "youtu.be", "googlevideo.com"):
        target = request.stream_url
    elif request.title and request.title != "Unknown Track":
        target = f"ytsearch1:{request.title}"

    if target:
        ydl_opts = {
            'format': 'bestaudio/best',
            'outtmpl': temp_download_tmpl,
            'quiet': True,
            'noplaylist': True,
            'remote_components': YTDLP_REMOTE_COMPONENTS,
            'socket_timeout': 20,
            'postprocessors': [{
                'key': 'FFmpegExtractAudio',
                'preferredcodec': 'mp3',
                'preferredquality': '96',
            }],
        }
        try:
            with yt_dlp.YoutubeDL(ydl_opts) as ydl:
                ydl.download([target])
            
            if os.path.exists(temp_mp3):
                result = _analyze_audio_structure(temp_mp3, title, total_duration_ms, force_deep=deep, min_segment_sec=min_seg)
                if result is not None:
                    return result
        except Exception as e:
            print(f"Failed to download/analyze audio for {title}: {e}")
        finally:
            remove_temp_files(unique_id)

    # Procedural beat-aligned fallback
    sections = _generate_procedural_sections(total_duration_ms, bpm=120.0)
    return SongStructureResponse(
        title=title,
        duration_ms=total_duration_ms,
        bpm=120.0,
        sections=sections,
        is_ai_analyzed=False,
        tier_used="procedural_fallback"
    )

@app.post("/analyze-structure-file", response_model=SongStructureResponse)
def analyze_structure_file( # not async: the analysis would block every other request, including streams
    file: UploadFile = File(...),
    title: Optional[str] = Form("Unknown Track"),
    duration_ms: Optional[int] = Form(None),
    min_segment_sec: Optional[float] = Form(10.0),
    deep_analysis: Optional[bool] = Form(False)
):
    total_duration_ms = duration_ms or 180000
    temp_path = None
    min_seg = min_segment_sec if min_segment_sec is not None else 10.0
    deep = bool(deep_analysis)
    try:
        suffix = os.path.splitext(file.filename or "")[1] or ".mp3"
        temp_file = tempfile.NamedTemporaryFile(delete=False, suffix=suffix, dir=TEMP_DIR)
        temp_path = temp_file.name
        temp_file.close()

        with open(temp_path, "wb") as buffer:
            shutil.copyfileobj(file.file, buffer)

        result = _analyze_audio_structure(temp_path, title or "Unknown Track", total_duration_ms, force_deep=deep, min_segment_sec=min_seg)
        if result is not None:
            return result
    except Exception as e:
        print(f"Error analyzing uploaded audio file: {e}")
    finally:
        if temp_path and os.path.exists(temp_path):
            try:
                os.unlink(temp_path)
            except Exception:
                pass

    sections = _generate_procedural_sections(total_duration_ms, bpm=120.0)
    return SongStructureResponse(
        title=title or "Unknown Track",
        duration_ms=total_duration_ms,
        bpm=120.0,
        sections=sections,
        is_ai_analyzed=False,
        tier_used="procedural_fallback"
    )

if __name__ == "__main__":
    import uvicorn
    uvicorn.run("main:app", host="0.0.0.0", port=8000)

